package org.liberationdata.mail.invites

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.Misread
import org.liberationdata.mail.gmail.NotSentException
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.SendUncertainException
import org.liberationdata.mail.gmail.addressed
import org.liberationdata.mail.imap.SmtpAddress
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
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale
import java.util.UUID

/*
 * Invitations sent from Mail (#238): GNOME Calendar can't send them, so Mail does. The page gives the meeting as the
 * person set it ([NewEvent]); the service writes the mail and its REQUEST ([InviteRequest]), sends it as any message
 * (the Outbox, Undo, OnceOutbox), keeps the event ([OrganisedEventNode]) once it has gone, counts the guests' replies
 * as they arrive ([countReplies], [GuestReplies]), changes or cancels it ([plan], [cancel], #241), and makes the organiser's own copy for their calendar app ([publish]).
 */

/** A meeting as New invitation gives it. Times are wall times in [zone] (the person's own, an IANA name, or an offset where their computer's zone is one). */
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
data class EventVersion(
    val event: String,
    val sequence: Long,
    /** One date of a repeating event alone (#567), by the day the series has it on, `2027-01-05`; null: all of it. */
    val date: String? = null,
    /** With [date]: that date and all after it, cancelled (#617) or changed (#618). */
    val after: Boolean = false,
)

/**
 * A date of a repeating event changed or cancelled on its own (#567): the [day] the series has it on, the [event] it is now (null:
 * cancelled), the SEQUENCE that made it so, and that its guests were last asked to answer it at ([askedAt]; null: not since
 * the series'). [extra]: those invited to it alone, and [off], the series' guests who aren't, by address (#619): anyone else the series
 * has, or is given later, is its guest. Kept as JSON ([OrganisedEventNode.dates]).
 */
data class OneDate(
    val day: String, val sequence: Long, val askedAt: Long? = null, val event: NewEvent? = null,
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val extra: List<Extra> = emptyList(),
    @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val off: List<String> = emptyList(),
)

/** A guest of one date alone (#619), their answer for it ([Guest.answer]), and the SEQUENCE they were last asked at. */
data class Extra(val guest: Guest, val askedAt: Long)

/** A mail to [guests] about the date on [day] alone (#619), as it goes: kept until it has. [kind]: what it says to them, which one that never went still owes. */
data class DateMail(val day: String, val kind: InviteRequest.Kind, val guests: List<Party>, val calendar: String, val subject: String, val text: String, val html: String) {
    /** A CANCEL, else a REQUEST. */
    @get:JsonIgnore
    val cancel: Boolean get() = kind.cancels
}

/** The other half of a repeating event changed from the date on [day] on (#618): its id. Kept as JSON ([OrganisedEventNode.goesOnFrom], [OrganisedEventNode.goesOnIn]). */
data class LinkedEvent(val event: String, val day: String)

/** Where a repeating event was ended for a new invitation to go on (#618): before [day], [own] its dates from there on that were changed or cancelled on their own (none when it is the last alone). Kept as JSON ([OrganisedEventNode.splitAt]), for the new one if it hasn't gone yet. */
data class SplitAt(val day: String, val own: List<OneDate>)

/** A date of a repeating event for the banner (#567): its [day] in the series, [date] as an answer to it names it, when it is now, and whether it was changed ([event], as New invitation sets it) or [cancelled] on its own; [times], how many are left from it on, itself counted, of one that ends after so many, and [first], when none before it is still on, so that from it on is all of them (#618), and [last], the last there is (#625); [guests], who is invited to it, when not just the series' guests (#619). */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class SeriesDateJson(val day: String, val date: String, val start: String, val end: String, val event: NewEvent? = null, val cancelled: Boolean? = null, val times: Int? = null, val first: Boolean? = null, val guests: List<PartyJson>? = null, val last: Boolean? = null)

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

/**
 * A guest as the banner shows them: [passedTo], who they passed the invitation on to, if they did; [dates], what they said
 * of single dates (#242); [misread], their address was read wrongly, so a cancellation leaves them out (#599).
 */
data class GuestJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null, @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val dates: List<DateAnswerJson> = emptyList()) {
    @get:JsonInclude(JsonInclude.Include.NON_DEFAULT)
    val misread: Boolean = Misread.looksSo(email)
}

/**
 * A reply to an event organised here, as its banner shows it: who, and what they answered. A guest passing it on:
 * [passedTo], no answer. A delegate answering for a guest: their own address and answer, [answeredFor] the guest; it
 * isn't counted. [date]: the one date of a repeating event it is about (#242), when it is now if it was moved (#567); none, all of it.
 * [dates]: what the same reply answers of other single dates (#576).
 */
data class ReplyJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null, val answeredFor: PartyJson? = null, @get:JsonInclude(JsonInclude.Include.NON_NULL) val date: String? = null, @get:JsonInclude(JsonInclude.Include.NON_EMPTY) val dates: List<DateAnswerJson> = emptyList())

/** A METHOD:REPLY's event: what Mail reads of a guest's answer. [recurrenceId]: the one date it is about, as written, with the zones it may name (#242). [event]: its own lines, where it has no SEQUENCE to say which version it answers (Zoho Calendar's, #804): its time does. */
data class ReplyCalendar(val uid: String, val sequence: Long, val attendees: List<Attendee>, val recurrenceId: Prop? = null, val zones: Map<String, Component> = emptyMap(), val event: Component? = null) {
    companion object {
        /** The answers in a reply, all to one event: to the whole of it first, if there is one, then those for single dates (#576), [Organised.MOST_DATES] at most. Empty for no reply. */
        fun read(bytes: ByteArray): List<ReplyCalendar> = runCatching {
            val cal = ICalendar.parse(bytes) ?: return emptyList()
            if (cal.first("METHOD")?.value?.trim()?.uppercase(Locale.ROOT) != "REPLY") return emptyList()
            val (dates, whole) = cal.children("VEVENT").partition { it.first("RECURRENCE-ID") != null }
            val all = (whole.take(1) + dates.take(Organised.MOST_DATES)).map { it to it.first("UID")?.value?.trim() }
            val uid = all.firstOrNull()?.second?.takeIf { it.isNotEmpty() } ?: return emptyList()
            val zones = Invitation.zonesOf(cal)
            all.filter { it.second == uid }.map { (event, _) -> ReplyCalendar(
                uid = uid,
                sequence = event.first("SEQUENCE")?.value?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                attendees = event.all("ATTENDEE").mapNotNull { a ->
                    val email = Invitation.address(a.value) ?: return@mapNotNull null
                    val name = a.param("CN")?.trim()?.takeIf { it.isNotEmpty() && !it.equals(email, ignoreCase = true) }
                    Attendee(Party(email, name), a.param("PARTSTAT")?.uppercase(Locale.ROOT) ?: "NEEDS-ACTION", a)
                },
                recurrenceId = event.first("RECURRENCE-ID"),
                zones = zones,
                event = event.takeIf { it.first("SEQUENCE") == null },
            ) }
        }.getOrDefault(emptyList())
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
    fun plan(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Plan = plan(asked, e, account, organizerName, own, null)

    /** As above; [from], the repeating event a new invitation goes on from (#618). */
    private fun plan(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>, from: GoesOn?): Plan {
        if (asked.change?.date != null) return planDate(asked, asked.change, e, own)
        val typed = planned(asked, e, account, organizerName, own).let { p -> if (from == null) p else p.copy(note = listOfNotNull(InviteRequest.continues(from.was, from.day), p.note?.let(InviteRequest::withoutContinues)).joinToString("\n\n")) }
        // One typed both ways, with the letters of their domain and as DNS has it, is one guest (#603).
        val planned = typed.copy(guests = typed.guests.distinctBy { SmtpAddress.compared(it.email) })
        val id = OrganisedEventNode.idOf(account, planned.uid)
        val kept = asked.change?.let { changing(asked, it) } ?: store.organisedEvent(id)?.also { stillAsked(it, asked, null) }
        val tries = store.eventTries(id)
        // The guests as read, not as typed: a comma or a space more, or another order, is no change to send anyone. Their domains as
        // written, and one typed both ways twice, as an older Mail's tries have them: another way would send one of those again (#603).
        val guests = typed.guests.map { listOf(Invites.typed(it.email), it.name) }.sortedBy { it.first() }
        val said = JSON.writeValueAsString(mapOf("to" to guests, "event" to e))
        again(asked, planned, tries, said)?.let { return it }
        // As calendars read it: from a time the clocks skip it starts later than it says, and one that ends by then is no meeting they can show (#314).
        // Not of a version tried already, by a Mail from before this: that one may have gone.
        withLength(planned, kept?.sendId == asked.sendId || tries.any { it.press == asked.sendId })
        val sets = planned.copy(sequence = above(kept, tries))
        // Edited once it had gone, its dates are still those of the event it goes on from: another end alone drops none.
        val set = update(asked, sets, kept, unsettled(kept, tries), account, from?.datesOf(sets))
        val next = if (from == null || kept != null) set else set.copy(goesOnFrom = JSON.writeValueAsString(LinkedEvent(from.event, from.day.toString())), goesOnIn = from.goesOnIn)
        return fresh(asked, planned, next, kept, tries, said)
    }

    /** A repeating event [was], [event] its id, changed from [day] on (#618): [own], its dates from there on changed or cancelled on their own; [goesOnIn], the one it went on in already, from a later day, which the new one now goes on in. */
    private data class GoesOn(val event: String, val was: Planned, val day: LocalDate, val own: List<OneDate>, val goesOnIn: String?) {
        /** Those of [own] the new invitation [p] keeps: all that are dates of it, when it is at the same time and repeats the same, as a change of the whole keeps them; else none. Nor when it has only one date: that is what the window shows (#625). */
        fun datesOf(p: Planned): List<OneDate> {
            if (p.repeat?.every != was.repeat?.every || p.copy(repeat = null).time != was.on(day).time || (!p.allDay && p.zone.normalized() != was.zone.normalized())) return emptyList()
            if (p.repeat!!.days(p.first).take(2).count() < 2) return emptyList()
            return own.filter { d -> LocalDate.parse(d.day).let { at -> p.repeat.days(p.first).takeWhile { it <= at }.lastOrNull() == at } }.map { d -> d.copy(sequence = 0, askedAt = null, extra = d.extra.map { Extra(Guest(it.guest.email, it.guest.name), 0) }) }
        }
    }

    /** What a change of a repeating event from a date on sends (#618): [ending] ends the event kept before it, then [goesOn] invites to the rest. [day] in words. */
    class Split(val ending: Plan, val endingAsked: SendRequest, val goesOn: Plan, val goesOnAsked: SendRequest, val event: String, val day: LocalDate) {
        val dayWords: String get() = InviteRequest.dayWords(day)
    }

    /** The send id of the mail that ends an event before the date the press [sendId] changes it from (#618). */
    private fun endingId(sendId: String) = derived(sendId, "ending", 0)

    /** Whether the first mail of [asked], a change from a date on, went by an earlier try, or may have. */
    fun endingMayHaveGone(asked: SendRequest): Boolean = asked.change?.let { v -> endingId(asked.sendId!!).let { id -> store.organisedEvent(v.event)?.sendId == id || store.eventTries(v.event).any { it.press == id } } } == true

    /**
     * The sends that change a repeating event from one of its dates on (#618): two mails, as the big calendars do, since not every one
     * reads RANGE=THISANDFUTURE ([ending]). Both are planned before either goes, so what is refused is before anything is sent. The first
     * has a send id made from the press's, so asked again it is the same one, and what has gone isn't sent twice. Null when no
     * date is left before it: then it is a change of the whole.
     */
    fun split(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Split? {
        val version = asked.change!!
        val kept = store.organisedEvent(version.event)
        // Sent as a change of the whole by an earlier try of this press.
        if (kept?.sendId == asked.sendId) return null
        val id = endingId(asked.sendId!!)
        // Looked for in Sent only when it was tried, which is always kept.
        val first = asked.copy(sendId = id, event = null, change = null, cancel = version, retry = asked.retry && endingMayHaveGone(asked))
        val ending = ending(first, version, split = true) ?: return null
        val at = JSON.readValue<SplitAt>(ending.event.splitAt!!)
        // Ended or not yet, it is at the same time and repeats the same.
        val from = GoesOn(version.event, kept?.let(::whole) ?: throw SendRefusedException(UNREADABLE), LocalDate.parse(at.day), at.own, kept.goesOnIn?.takeIf { (linkedDay(it) ?: "") > at.day })
        val new = OrganisedEventNode.idOf(account, uidOf(asked.sendId, account))
        val tried = store.organisedEvent(new) != null || store.eventTries(new).isNotEmpty()
        val second = asked.copy(change = null, retry = asked.retry && tried)
        return Split(ending, first, plan(second, e, account, organizerName, own, from), second, version.event, from.day)
    }

    /** Keeps that [split]'s two events belong together, once both have gone. */
    fun link(split: Split): Unit = synchronized(counting) {
        store.organisedEvent(split.event)?.let { e ->
            val link = JSON.writeValueAsString(LinkedEvent(split.goesOn.event.id, split.day.toString()))
            if (e.goesOnIn != link) store.saveOrganisedEvent(e.copy(goesOnIn = link)).also { store.changes.publish(Changes.Kind.ANSWERS, setOf(e.id)) }
        }
    }

    /** The day [e] was ended before for a new invitation that hasn't gone, as far as Mail knows (#618): its guests were told that one follows. Null for none, and once it is changed again. */
    fun goesOnUnsent(e: OrganisedEventNode): String? = e.splitAt?.let { runCatching { JSON.readValue<SplitAt>(it).day }.getOrNull() }?.takeIf { it != linkedDay(e.goesOnIn) }

    /** The day [e] goes on from in another invitation (#618). Null for none, and while [e], given a later end since, has dates from then on itself. */
    fun goesOnIn(e: OrganisedEventNode): String? = linkedDay(e.goesOnIn)?.takeIf { day -> whole(e)?.let { w -> (w.repeat?.days(w.first) ?: sequenceOf(w.first)).none { it.toString() >= day } } == true }

    /**
     * Whether the date that [invite], a copy in Sent of one date's own change, is about may be one of a new invitation's now, which was to
     * go on from [e] (#618). By the day the copy itself names, as the series had it then: [e] may be at another time, in another zone or cancelled since.
     */
    internal fun elsewhere(e: OrganisedEventNode, invite: Invitation): Boolean = e.splitFrom?.let { from -> dayNamed(invite)?.let { it >= LocalDate.parse(from) } } == true

    /** The day [invite]'s own RECURRENCE-ID names. */
    private fun dayNamed(invite: Invitation): LocalDate? = invite.recurrenceId?.value?.trim()?.take(8)?.let { runCatching { LocalDate.parse(it, DateTimeFormatter.BASIC_ISO_DATE) }.getOrNull() }

    /**
     * The guests now of the date that [invite], a cancellation of one date of [e], is about, in the new invitation that went on from [e] and has
     * it still (#618): it may have been one guest's alone (#619), the date going on for the others. By its day, as [elsewhere]: the new one may be at
     * another time. Null when none has a date on it, or it is off there too.
     */
    internal fun guestsElsewhere(e: OrganisedEventNode, invite: Invitation): List<Guest>? = if (elsewhere(e, invite)) guestsAfter(e, dayNamed(invite)!!) else null

    /** As above, of the date on [day]: in the invitation [e] goes on in, or in one that goes on from there. That one may have been ended by no split of its own, when [e] was split again from an earlier date. */
    private fun guestsAfter(e: OrganisedEventNode, day: LocalDate): List<Guest>? {
        val next = e.goesOnIn?.let { runCatching { JSON.readValue<LinkedEvent>(it).event }.getOrNull() }?.let(store::organisedEvent) ?: return null
        val whole = whole(next)?.takeIf { w -> !cancelled(next) && (w.repeat?.days(w.first) ?: sequenceOf(w.first)).takeWhile { it <= day }.lastOrNull() == day } ?: return guestsAfter(next, day)
        val own = dates(next).firstOrNull { it.day == day.toString() } ?: return guests(next)
        return if (own.event == null) null else guestsFor(next, whole.on(day).dateKey, own)
    }

    /** The day [json], a [LinkedEvent], says. */
    fun linkedDay(json: String?): String? = json?.let { runCatching { JSON.readValue<LinkedEvent>(it).day }.getOrNull() }

    /** Refuses a meeting the clocks leave no length; [more]: something of it went, or may have, before. */
    private fun withLength(planned: Planned, more: Boolean) {
        if (planned.allDay || planned.end!!.atZone(planned.zone).toInstant().isAfter(planned.start!!.atZone(planned.zone).toInstant())) return
        // Only a start in the hour skipped comes to this: any other keeps its order.
        val (from, to) = planned.zone.rules.getTransition(planned.start).let { InviteRequest.TIME.format(it.dateTimeBefore) to InviteRequest.TIME.format(it.dateTimeAfter) }
        throw SendRefusedException("The clocks go forward from $from to $to that day, which leaves this meeting no length, so ${if (more) "nothing more" else "nothing"} was sent. Choose a start at $to or later, and an end after it.")
    }

    /**
     * The send that changes one date of a repeating event (#567), or, [e] null, cancels it: to every guest, that date alone (its RECURRENCE-ID),
     * the others staying as they are. They are asked again for it only when its time changes. After a version that may
     * have gone, they are sent the whole event as it now is instead: whatever that one said, this says all of it.
     */
    private fun planDate(asked: SendRequest, version: EventVersion, e: NewEvent?, me: Set<String> = emptySet()): Plan {
        val kept = changing(asked, version)
        val tries = store.eventTries(kept.id)
        val people = guests(kept).map { Party(it.email, it.name) }
        // Before Guests is read: typed again in this window, it would still be wrong for the whole event.
        if (e != null) misread(people)
        val typed = if (e == null) emptyList() else asked.addressed(toNamed = "Guests").let { it.to + it.cc }.map { Party(it.email, it.name) }
        // Its own guests only when they aren't the series': an older Mail's tries say nothing of them.
        val alone = typed.takeIf { t -> t.isNotEmpty() && (t.any { !it.among(people) } || people.any { !it.among(t) }) }?.map { Invites.normal(it.email) }?.distinct()?.sorted()
        val said = if (e == null) "$CANCELLING ${version.date}" else JSON.writeValueAsString(mapOf("date" to version.date, "event" to e) + (alone?.let { mapOf("to" to it) }.orEmpty()))
        again(asked, null, tries, said)?.let { return it }
        val whole = whole(kept) ?: throw SendRefusedException(UNREADABLE)
        val day = dayOf(whole, version)
        val before = dates(kept)
        val was = before.firstOrNull { it.day == day.toString() }
        if (was != null && was.event == null) throw SendRefusedException("That date was cancelled, so nothing was sent.")
        if (tries.any { it.sequence > kept.sequence }) misread(people)
        val had = invited(people, was)
        // As they were, one the account's own address by now among them: left so.
        val same = typed.all { it.among(had) } && had.all { it.among(typed) }
        val set = e?.let { dateSet(if (same) asked.copy(to = "", cc = null) else asked, whole, day, it, kept.account, had, me) }
        if (set != null) withLength(set, kept.sendId == asked.sendId || tries.any { it.press == asked.sendId })
        val unsettled = laterThan(kept, tries)
        val sequence = above(kept, tries)
        /** When [day] is, as [n] has it; null: cancelled, or not known. */
        fun time(n: OrganisedEventNode) = whole(n)?.takeIf { !cancelled(n) }?.let { w -> dates(n).firstOrNull { it.day == day.toString() }.let { d -> if (d == null) w.on(day) else d.event?.let { w.on(day, it) } } }?.time
        val moved = set != null && (listOf(kept) + unsettled).any { time(it) != set.time }
        val extra = set?.guests.orEmpty().filter { !it.among(people) }.map { p ->
            was?.extra?.firstOrNull { it.guest.party.same(p) }?.takeIf { !moved }?.let { it.copy(guest = it.guest.copy(email = p.email, name = p.name ?: it.guest.name)) } ?: Extra(Guest(p.email, p.name), sequence)
        }
        val off = if (set == null) emptyList() else people.filter { !it.among(set.guests) }.map { Invites.normal(it.email) }
        val dates = (before.filter { it.day != day.toString() } + OneDate(day.toString(), sequence, if (moved) sequence else was?.askedAt, set?.event(), extra, off)).sortedBy { it.day }
        // What they said of the date as it was is no answer to it as it is.
        val guests = guests(kept).map { g -> if (moved || set == null || Invites.normal(g.email) in off) g.copy(dates = g.dates.filter { it.date != whole.on(day).dateKey }) else g }
        val next = if (unsettled.isNotEmpty()) {
            update(asked, whole.copy(sequence = sequence), kept.copy(guests = JSON.writeValueAsString(guests)), unsettled(kept, tries), kept.account, dates).copy(about = day.toString())
        } else {
            // A cancelled one is said as the guests have it: moved before, at that time.
            val as0 = was?.event?.let { whole.on(day, it) } ?: whole.on(day).copy(replaces = whole.on(day))
            val date = (set ?: as0).copy(sequence = sequence, answers = if (moved) emptyMap() else answers(guests, whole.on(day).dateKey, was) + answers(extra.map { it.guest }))
            val mails = dateMails(day, date.takeIf { set != null }, as0.copy(sequence = sequence), people, had, pending(kept, day), changed = set == null || moved || set.event() != as0.event())
                .ifEmpty { throw SendRefusedException(if (had.isEmpty()) "No one is invited to that date, so there is no one to tell and nothing was sent." else NO_ONE) }
            // Invited to it before being told they are off the whole (#241): that goes first, or it would cancel this too.
            val first = kept.untold?.takeIf { set != null && untold(kept).any { p -> p.among(set.guests) } }?.let { listOf(untoldMail(day, it)) }.orEmpty()
            kept.copy(
                sequence = sequence,
                calendar = InviteRequest.request(withDates(whole.copy(answers = answers(guests)), dates, guests), now()),
                guests = JSON.writeValueAsString(guests),
                sendId = asked.sendId!!,
                askedAt = kept.askedAt ?: kept.sequence,
                dates = JSON.writeValueAsString(dates),
                about = day.toString(),
                oneDate = (first + mails).first().calendar,
                dateMail = JSON.writeValueAsString((first + mails).first()),
                dateMails = mailsJson(dateMailsOf(kept).filter { m -> m.day != day.toString() } + (first + mails).drop(1)),
                untold = kept.untold.takeIf { first.isEmpty() },
                endedFrom = null,
                endedMoved = null,
                splitAt = null,
            )
        }
        return fresh(asked, whole, next, kept, tries, said)
    }

    // ---- guests of one date alone (#619) ----

    private val Guest.party get() = Party(email, name)
    private fun Party.same(o: Party) = Invites.normal(email) == Invites.normal(o.email)
    private fun Party.among(them: List<Party>) = them.any { same(it) }

    /** Who is invited to a date, [d] as it was changed on its own, of a series with the guests [people]. */
    private fun invited(people: List<Party>, d: OneDate?): List<Party> =
        if (d == null) people else people.filter { Invites.normal(it.email) !in d.off } + d.extra.map { it.guest.party }.filter { !it.among(people) }

    /** The versions of an event handed over after [kept], which may have gone, as they would be kept. */
    private fun laterThan(kept: OrganisedEventNode?, tries: List<EventTryNode>): List<OrganisedEventNode> = tries.filter { it.sequence > (kept?.sequence ?: -1) }.map(::next)

    private fun dateMailsOf(e: OrganisedEventNode?): List<DateMail> = e?.dateMails?.let { JSON.readValue<List<DateMail>>(it) }.orEmpty()
    private fun mailsJson(m: List<DateMail>): String? = m.takeIf { it.isNotEmpty() }?.let(JSON::writeValueAsString)
    /** Those mails of [e]'s about [day] that haven't gone yet. */
    private fun pending(e: OrganisedEventNode, day: LocalDate) = dateMailsOf(e).filter { it.day == day.toString() }

    /** The mail about the date [p] to [guests], who have the whole series, or, [single], that date alone: to them it is a meeting of its own, and no other dates are spoken of. */
    private fun dateMail(p: Planned, kind: InviteRequest.Kind, guests: List<Party>, single: Boolean): DateMail {
        val words = if (single) p.copy(replaces = null) else p
        val day = p.replaces!!.first.toString()
        // The REQUEST lists everyone invited to it; the CANCEL those it goes to.
        val calendar = if (kind.cancels) InviteRequest.cancel(p.copy(guests = guests, answers = emptyMap()), now()) else InviteRequest.request(p, now())
        return DateMail(day, kind, guests, calendar, InviteRequest.subject(words, kind), InviteRequest.text(words, kind), InviteRequest.html(words, kind))
    }

    /** [untold], the CANCEL of the whole event to those taken off it, as a mail of the change that invites one of them to [day]. */
    private fun untoldMail(day: LocalDate, untold: String): DateMail {
        val p = Planned.of(untold) ?: throw SendRefusedException(UNREADABLE)
        val kind = InviteRequest.Kind.REMOVED
        return DateMail(day.toString(), kind, p.guests, untold, InviteRequest.subject(p, kind), InviteRequest.text(p, kind), InviteRequest.html(p, kind))
    }

    /** The cancellations among [pending] still owed, as they were written, each by the date as those guests knew it; not to those [but] says hear otherwise. */
    private fun stillOff(pending: List<DateMail>, but: (Party) -> Boolean): List<DateMail> =
        pending.filter { it.cancel }.map { m -> m.copy(guests = m.guests.filterNot(but)) }.filter { it.guests.isNotEmpty() }

    /** Those of [pending] not invited yet, as far as Mail knows. */
    private fun uninvited(pending: List<DateMail>): List<Party> = pending.filter { it.kind == InviteRequest.Kind.NEW }.flatMap { it.guests }

    /**
     * The mails that make the date on [day] what [set] says (null: cancelled), [was] being what it was, for guests who [had] it, of a series
     * with the guests [people]. Those who stay hear of it only when it [changed] in more than its guests; one added is invited, one taken off told so.
     * [pending]: those of an earlier version that haven't gone. In order, the first one the send itself; none that can go to no one.
     */
    private fun dateMails(day: LocalDate, set: Planned?, was: Planned, people: List<Party>, had: List<Party>, pending: List<DateMail>, changed: Boolean): List<DateMail> {
        // Not invited yet: as if added now.
        val knew = had.filter { !it.among(uninvited(pending)) }
        // Nor told yet of an earlier change.
        val owed = pending.filter { !it.cancel }.flatMap { it.guests }.filter { it.among(knew) }
        // An invitation that didn't go, as far as Mail knows, may have all the same.
        val gone = had.filter { set == null || !it.among(set.guests) }
        val off = stillOff(pending) { it.among(gone) || (set != null && it.among(set.guests)) }
        fun mails(p: Planned, to: List<Party>, series: InviteRequest.Kind, single: InviteRequest.Kind): List<DateMail> {
            val (all, one) = to.partition { it.among(people) }
            return listOfNotNull(all.takeIf { it.isNotEmpty() }?.let { dateMail(p, series, it, false) }, one.takeIf { it.isNotEmpty() }?.let { dateMail(p, single, it, true) })
        }
        val all = if (set == null) mails(was, gone, InviteRequest.Kind.DATE_CANCELLED, InviteRequest.Kind.CANCELLED) + off else {
            val added = set.guests.filter { !it.among(knew) }
            val stay = set.guests.filter { it.among(knew) }
            val everyone = changed || (added.isEmpty() && gone.isEmpty() && off.isEmpty() && owed.isEmpty())
            mails(set, if (everyone) stay else stay.filter { it.among(owed) }, InviteRequest.Kind.DATE_CHANGED, InviteRequest.Kind.CHANGED) +
                listOfNotNull(added.takeIf { it.isNotEmpty() }?.let { dateMail(set, InviteRequest.Kind.NEW, it, true) }) +
                mails(was, gone, InviteRequest.Kind.DATE_REMOVED, InviteRequest.Kind.REMOVED) + off
        }
        return all.filter { !it.cancel || told(it.guests).isNotEmpty() }
    }

    /**
     * The mails to guests of single dates that a version of the whole event takes with it: [base] as it is now, with [dates] (null: cancelled), [was] what
     * it was, [kept] and [later] the versions before it. A date kept as it was says nothing to them, but what they weren't told yet: they have it. One gone,
     * by another time or repeat, or with the whole, is cancelled for those invited to it alone, who aren't sent the whole.
     */
    private fun mailsWith(base: Planned, was: Planned, dates: List<OneDate>?, kept: OrganisedEventNode?, later: List<OrganisedEventNode>): List<DateMail> {
        val versions = listOfNotNull(kept) + later
        val before = versions.map { v -> dates(v).associateBy { it.day } }
        val now = dates.orEmpty().associateBy { it.day }
        // Sent the whole, or the cancellation of all of it.
        val whole = base.guests + kept?.let { k -> guests(k).map { it.party } + untold(k) }.orEmpty()
        // Told they are off the whole, which a version that may have gone invited them to: a date of theirs is news again after that.
        val lost = later.flatMap { guests(it) }.map { it.party }.filter { !it.among(base.guests) }
        return (before.flatMap { it.keys } + now.keys + dateMailsOf(kept).map { it.day }).distinct().sorted().flatMap { d ->
            val day = LocalDate.parse(d)
            val new = now[d]
            val owed = dateMailsOf(kept).filter { it.day == d }
            // With none kept (a new invitation that goes on from another, #618), what a try of it was to send after its first mail: that never went.
            val pending = if (kept == null) dateMailsOf(later.lastOrNull()).filter { it.day == d } else owed
            // As every version before had it: news only to those not told of it yet.
            val same = versions.isNotEmpty() && before.all { it[d]?.sequence == new?.sequence && it[d]?.event == new?.event }
            val set = base.changed.firstOrNull { it.replaces!!.first == day }?.copy(sequence = base.sequence)
            val extras = new?.extra?.map { it.guest.party }.orEmpty()
            // Not those a later version was to invite after its first mail: that one not known to have gone, theirs never was sent.
            val knew = versions.flatMap { v ->
                val never = if (v === kept) emptyList() else uninvited(dateMailsOf(v).filter { it.day == d })
                dates(v).firstOrNull { it.day == d }?.extra.orEmpty().map { it.guest.party }.filter { !it.among(never) }
            }.distinctBy { Invites.normal(it.email) }
            val gone = knew.filter { !it.among(extras) && !it.among(whole) }
            val (invited, uninvited) = extras.filter { p -> !same || p.among(lost) || pending.any { !it.cancel && p.among(it.guests) } }.partition { it.among(knew) && !it.among(lost) && !it.among(uninvited(pending)) }
            // They are sent the whole: that this date isn't theirs is said after, above it ([highest]).
            val off = if (new?.event == null) emptyList() else base.guests.filter { p -> Invites.normal(p.email) in new.off && (!same || pending.any { it.cancel && p.among(it.guests) }) }
            val last = before.mapNotNull { it[d]?.event }.lastOrNull()?.let { was.on(day, it) } ?: was.on(day).copy(replaces = was.on(day))
            listOfNotNull(
                invited.takeIf { it.isNotEmpty() }?.let { dateMail(set!!, InviteRequest.Kind.CHANGED, it, true) },
                uninvited.takeIf { it.isNotEmpty() }?.let { dateMail(set!!, InviteRequest.Kind.NEW, it, true) },
                off.takeIf { it.isNotEmpty() }?.let { dateMail(set!!.copy(sequence = base.sequence + 1), InviteRequest.Kind.DATE_REMOVED, it, false) },
                gone.takeIf { it.isNotEmpty() }?.let { dateMail(last.copy(sequence = base.sequence), if (new?.event == null) InviteRequest.Kind.CANCELLED else InviteRequest.Kind.REMOVED, it, true) },
            ) + stillOff(owed) { it.among(whole) || it.among(extras) || it.among(gone) }
        }
    }

    /** [m] as a send, by [sendId]. */
    private fun message(asked: SendRequest, account: String, m: DateMail, sendId: String, retry: Boolean): SendRequest {
        val to = if (m.cancel) told(m.guests).ifEmpty { throw SendRefusedException(NO_ONE) } else m.guests
        return asked.copy(
            to = addressed(to), cc = null, bcc = null, subject = m.subject, text = m.text, html = m.html, inReplyTo = null, account = Ids.emailOf(account), draft = null, attachments = emptyList(),
            sendId = sendId, retry = retry, calendar = m.calendar, calendarMethod = if (m.cancel) "CANCEL" else "REQUEST", calendarFile = true,
        )
    }

    /** The date of [whole] on [day] as [e] sets it, checked as a meeting of its own is: in the series' zone, and all day only as the series is. */
    private fun dateSet(asked: SendRequest, whole: Planned, day: LocalDate, e: NewEvent, account: String, had: List<Party>, me: Set<String>): Planned {
        val p = planned(if (asked.to.isBlank()) asked.copy(to = addressed(had), cc = null) else asked, e.copy(repeat = null), account, null, if (asked.to.isBlank()) emptySet() else me)
        if (p.allDay != whole.allDay || (!p.allDay && p.zone.normalized() != whole.zone.normalized())) throw SendRefusedException("One date can’t be set in another way than the event’s others, so nothing was sent.")
        return whole.on(day, p.event()).copy(guests = p.guests.distinctBy { SmtpAddress.compared(it.email) })
    }

    /**
     * The send that cancels the event [asked] names (#241): to every guest, any still not told they were taken off it,
     * and any only a version that may have gone invited (#301); of those, whom it can go to ([told]).
     */
    fun cancel(asked: SendRequest, version: EventVersion): Plan {
        if (version.after) return ending(asked, version) ?: cancel(asked, version.copy(date = null, after = false))
        if (version.date != null) return planDate(asked, version, null)
        val e = changing(asked, version, cancelling = true)
        val tries = store.eventTries(e.id)
        again(asked, null, tries, CANCELLING)?.let { return it }
        val was = Planned.of(e.calendar) ?: throw SendRefusedException(UNREADABLE)
        val guests = (guests(e).map { Party(it.email, it.name) } + untold(e) + unsettled(e, tries).flatMap { it.guests }).distinctBy { Invites.normal(it.email) }
        val planned = was.copy(sequence = above(e, tries), guests = guests)
        // Nobody is asked anything by it: a reply to what they were last asked still says who answered what.
        val next = e.copy(sequence = planned.sequence, calendar = InviteRequest.cancel(planned, now()), sendId = asked.sendId!!, askedAt = e.askedAt ?: e.sequence, untold = null, dates = null, about = null, oneDate = null, endedFrom = null, endedMoved = null, splitAt = null,
            dateMail = null, dateMails = mailsJson(mailsWith(planned, was, null, e, laterThan(e, tries))))
        return fresh(asked, planned, next, e, tries, CANCELLING)
    }

    /**
     * The send that cancels a repeating event from one of its dates on (#617): the whole event to every guest, its repeat now ending
     * at the date before, as every calendar reads (RANGE=THISANDFUTURE isn't one Outlook knows). The dates left are as they
     * were, so nobody is asked again, but after a version that may have gone ([update]). Null when none is left: it is all of it then.
     * [split]: a new invitation goes on from that date (#618), which its words say.
     */
    private fun ending(asked: SendRequest, version: EventVersion, split: Boolean = false): Plan? {
        val kept = changing(asked, version, cancelling = true)
        // The same press, once all of it was cancelled by it.
        if (cancelled(kept)) return null
        val tries = store.eventTries(kept.id)
        val said = "${if (split) "split" else CANCELLING} from ${version.date}"
        again(asked, null, tries, said)?.let { return it }
        val whole = whole(kept) ?: throw SendRefusedException(UNREADABLE)
        val day = dayOf(whole, version)
        val own = dates(kept)
        val left = whole.repeat!!.days(whole.first).takeWhile { it < day }.toList()
        if (left.all { d -> own.any { it.day == d.toString() && it.event == null } }) return null
        misread(whole.guests)
        val ended = whole.copy(sequence = above(kept, tries), repeat = Repeat(whole.repeat.every, until = left.last().toString()))
        val dates = own.filter { LocalDate.parse(it.day) < day }
        // What they said of the dates that are gone goes with them.
        val guests = guests(kept).map { g -> g.copy(dates = g.dates.filterNot { over(ended, it.date) }) }
        val next = update(asked, ended, kept.copy(guests = JSON.writeValueAsString(guests)), unsettled(kept, tries), kept.account, dates, timed = whole)
        // The last alone is changed as it is now (the page's restOf): what it says is all of it, whatever it was changed to on its own.
        val alone = whole.repeat.endsOn(whole.first, day)
        // By the day it was moved to, a guest would take such a one to stay.
        val moved = own.filter { d -> LocalDate.parse(d.day) >= day && d.event != null && LocalDate.parse(d.event.date) < day }
        // Those who had another version may have other words or another place than this: said as all of it.
        val ends = next.copy(
            endedFrom = day.toString().takeIf { !unsure(kept) },
            endedMoved = moved.takeIf { it.isNotEmpty() }?.let(JSON::writeValueAsString),
            // Where it went on once, before it was given dates past that again, is no longer where it goes on.
            goesOnIn = next.goesOnIn.takeIf { !split || (linkedDay(it) ?: "") > day.toString() },
            splitAt = if (split) JSON.writeValueAsString(SplitAt(day.toString(), if (alone) emptyList() else own - dates.toSet())) else null,
            // From the last one left, not from [day]: the copy of a date it had on another weekday before may name a day between the two.
            splitFrom = if (split) listOfNotNull(next.splitFrom, left.last().plusDays(1).toString()).min() else next.splitFrom,
        )
        return fresh(asked, ended, ends, kept, tries, said)
    }

    /** The day of [whole] that [version] names, refused when it has no such date. */
    private fun dayOf(whole: Planned, version: EventVersion): LocalDate = day(version.date)?.takeIf { d -> whole.repeat?.days(whole.first)?.takeWhile { it <= d }?.lastOrNull() == d }
        ?: throw SendRefusedException("That isn’t a date of this event any more, so nothing was sent.")

    /** Refuses a REQUEST to [guests], a repeating event's, made where an address read wrongly can't be typed again for all of it (#599). */
    private fun misread(guests: List<Party>) {
        guests.firstOrNull { Misread.looksSo(it.email) }?.let {
            throw SendRefusedException("Mail read the letters of a guest's address wrongly, so nothing was sent: ${it.email.filterNot(Char::isISOControl)}. Choose Change… and All dates, type it again and send that first.")
        }
    }

    /** Whether [e] ends before the date replies name [key] (#617). */
    internal fun over(e: OrganisedEventNode, key: String): Boolean = whole(e)?.let { over(it, key) } == true

    /** Whether the date replies name [key] is after the last of [whole], a series that ends on a day. */
    private fun over(whole: Planned, key: String): Boolean = whole.repeat?.until?.let { key >= whole.on(LocalDate.parse(it).plusDays(1)).dateKey } == true

    /** Whether a version of [e] later than it was handed over and may have gone (#301): its guests may have that one. */
    fun unsure(e: OrganisedEventNode): Boolean = store.eventTries(e.id).any { it.sequence > e.sequence }

    /** The SEQUENCE above every version of an event: the one kept, and those handed over since. */
    private fun above(kept: OrganisedEventNode?, tries: List<EventTryNode>): Long = maxOf(kept?.let(::highest) ?: -1, tries.maxOfOrNull { highest(next(it)) } ?: -1) + 1

    /**
     * The highest SEQUENCE anything of [e] may have gone with: its own, or, sent as the whole ([OrganisedEventNode.oneDate] null) with a guest
     * off one of its dates (#619), the one after it. They are sent the whole, then the cancellation of that date, which a calendar may leave out unless it is above what it has (#631).
     */
    fun highest(e: OrganisedEventNode): Long = if (e.oneDate == null && dates(e).any { it.off.isNotEmpty() }) e.sequence + 1 else e.sequence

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

    /** A mail an event's last change still owes: to those taken off it ([mail] null), or guests of a single date (#619). [guests]: whom it goes to. */
    class Owed(val send: SendRequest, val mail: DateMail?, val guests: List<Party>)

    /**
     * Whether [owed] can't go before [other], which didn't (#628): both to one guest, about the same date or [other] the cancellation of
     * the whole. A cancellation gone after the invitation that follows it would undo it.
     */
    fun follows(owed: Owed, other: Owed): Boolean = owed.guests.any { it.among(other.guests) } &&
        (other.mail == null || other.mail.day == owed.mail?.day)

    /** The mails [e]'s last change still owes, those that can go to anyone. Always the same sends, so each goes once. */
    fun owed(e: OrganisedEventNode, asked: SendRequest): List<Owed> {
        val removed = e.untold?.let(Planned::of)?.takeIf { told(it.guests).isNotEmpty() }
        return listOfNotNull(removed?.let { Owed(message(asked, it, InviteRequest.Kind.REMOVED, e.untold, derived(e.sendId, "removed", e.sequence), retry = false), null, told(it.guests)) }) +
            dateMailsOf(e).filter { !it.cancel || told(it.guests).isNotEmpty() }.map { m -> Owed(message(asked, e.account, m, derived(e.sendId, "date ${m.day} ${m.cancel} ${m.guests.first().email}", e.sequence), retry = false), m, if (m.cancel) told(m.guests) else m.guests) }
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
     * then everyone is asked again, as Google does. [timed] is [planned], or, when that only ends sooner than [kept] (#617), as it was.
     * [dates]: those changed or cancelled on their own, where they aren't just [kept]'s.
     */
    private fun update(asked: SendRequest, planned: Planned, kept: OrganisedEventNode?, tries: List<Planned>, account: String, dates: List<OneDate>? = null, timed: Planned = planned): OrganisedEventNode {
        val was = kept?.let { Planned.of(it.calendar) ?: throw SendRefusedException(UNREADABLE) }
        val moved = (tries + listOfNotNull(was)).any { it.time != timed.time }
        // Moved, or repeating otherwise, from what it is, it has none of the dates changed on their own any more (#567). A try that may have gone doesn't count: this says all of it.
        val had = dates ?: kept?.takeIf { was?.time == timed.time }?.let(::dates).orEmpty()
        // Invited to the whole now, a guest of one date alone is one of the series' (#619); and one taken off a date, then off the whole, is a guest of that date if invited again.
        val people = planned.guests.map { Invites.normal(it.email) }.toSet()
        val later = laterThan(kept, store.eventTries(OrganisedEventNode.idOf(account, planned.uid)))
        val own = had.map { d ->
            fun time(e: NewEvent?) = e?.let { planned.on(LocalDate.parse(d.day), it).time }
            // At another time, or off, by a try that may have gone, or taken by it for the whole, which they are now told they are off: asked again too.
            val again = later.any { v -> time(dates(v).firstOrNull { it.day == d.day }?.event) != time(d.event) }
            val extra = d.extra.filter { Invites.normal(it.guest.email) !in people }.map { x -> if (again || tries.any { x.guest.party.among(it.guests) }) Extra(Guest(x.guest.email, x.guest.name), planned.sequence) else x }
            d.copy(extra = extra, off = d.off.filter { it in people })
        }
        // So is one date alone, changed or cancelled by a try that may have gone: for those who had it, that date is another now (#567).
        val askAgain = moved || (kept != null && store.eventTries(kept.id).any { it.sequence > kept.sequence && (it.said == CANCELLING || next(it).about != null) })
        val before = kept?.let(::guests).orEmpty().associateBy { Invites.normal(it.email) }
        val guests = planned.guests.map { p ->
            val g = before[Invites.normal(p.email)]?.takeIf { !askAgain }
            g?.copy(email = p.email, name = p.name ?: g.name) ?: Guest(p.email, p.name, dates = if (askAgain) emptyList() else had.mapNotNull { d ->
                // What they answered while invited to that date alone.
                d.extra.firstOrNull { it.guest.party.same(p) }?.guest?.takeIf { it.answer != null }?.let { DateAnswer(planned.on(LocalDate.parse(d.day)).dateKey, it.answer!!, it.at ?: 0, it.message.orEmpty()) }
            })
        }
        val update = planned.copy(answers = answers(guests))
        val removed = (before.values.map { Party(it.email, it.name) } + kept?.let(::untold).orEmpty() + tries.flatMap { it.guests })
            .distinctBy { Invites.normal(it.email) }.filter { Invites.normal(it.email) !in people }
        val all = withDates(update, own, guests)
        return OrganisedEventNode(
            id = OrganisedEventNode.idOf(account, planned.uid),
            account = account,
            uid = planned.uid,
            sequence = planned.sequence,
            calendar = InviteRequest.request(all, now()),
            guests = JSON.writeValueAsString(guests),
            sendId = asked.sendId!!,
            sentAt = kept?.sentAt ?: now().toEpochMilli(),
            // None kept: the versions that may have gone were an invitation's own, the first of them asked everyone.
            askedAt = if (askAgain) planned.sequence else kept?.let { it.askedAt ?: it.sequence } ?: tries.firstOrNull()?.sequence,
            // The meeting as those guests knew it.
            untold = removed.takeIf { it.isNotEmpty() }?.let { InviteRequest.cancel((was ?: tries.last()).copy(sequence = planned.sequence, guests = it), now()) },
            dates = own.takeIf { it.isNotEmpty() }?.let(JSON::writeValueAsString),
            dateMails = mailsJson(mailsWith(all, was ?: planned, own, kept, later)),
            goesOnFrom = kept?.goesOnFrom,
            goesOnIn = kept?.goesOnIn,
            splitFrom = kept?.splitFrom,
        )
    }

    /** The dates of [e] changed or cancelled on their own (#567), in order. */
    fun dates(e: OrganisedEventNode): List<OneDate> = oneDates(e.dates)

    private fun oneDates(json: String?): List<OneDate> = json?.let { d -> runCatching { JSON.readValue<List<OneDate>>(d) }.getOrNull() }.orEmpty()

    /** The meeting [e] is, its own dates left out ([withDates]) and each guest once, as [guests] has them; null when it can't be read. */
    private fun whole(e: OrganisedEventNode): Planned? = Planned.of(e.calendar)?.let { p -> p.copy(guests = p.guests.distinctBy { SmtpAddress.compared(it.email) }) }

    /** [p], a repeating meeting, with [dates] changed or cancelled on their own, and what [guests] have answered for each. */
    private fun withDates(p: Planned, dates: List<OneDate>, guests: List<Guest> = emptyList()): Planned = if (dates.isEmpty() || p.repeat == null) p else p.copy(
        changed = dates.mapNotNull { d -> d.event?.let { p.on(LocalDate.parse(d.day), it).copy(sequence = d.sequence, guests = invited(p.guests, d), answers = answers(guests, p.on(LocalDate.parse(d.day)).dateKey, d) + answers(d.extra.map { x -> x.guest })) } },
        without = dates.filter { it.event == null }.map { LocalDate.parse(it.day) },
    )

    /** What [guests] have answered for the date replies name [key] ([answer]), by address. */
    private fun answers(guests: List<Guest>, key: String, own: OneDate?): Map<String, Answer> = guests.mapNotNull { g -> Answer.of(answer(g, key, own))?.let { g.email to it } }.toMap()

    /** What [g] says of the date replies name [key]: for that date, else for all of them, unless they were asked for it since ([own], as it was changed on its own). */
    private fun answer(g: Guest, key: String, own: OneDate?): String? = g.dates.firstOrNull { it.date == key }?.answer ?: g.answer.takeIf { own?.askedAt == null }

    /**
     * What the banners of [e]'s copies in Sent say of its dates (#567): the [COMING] next, and each changed or cancelled on its own. Empty for one that
     * doesn't repeat, or was cancelled.
     */
    fun seriesDates(e: OrganisedEventNode): List<SeriesDateJson> {
        val whole = whole(e)?.takeIf { it.repeat != null && !cancelled(e) } ?: return emptyList()
        val own = dates(e).associateBy { it.day }
        val first = whole.repeat!!.days(whole.first).firstOrNull { d -> own[d.toString()].let { it == null || it.event != null } }
        fun end(p: Planned) = p.endDate?.atStartOfDay(here())?.toInstant() ?: p.end!!.atZone(p.zone).toInstant()
        fun json(day: LocalDate): SeriesDateJson {
            val o = own[day.toString()]
            val p = o?.event?.let { whole.on(day, it) } ?: whole.on(day)
            fun iso(d: LocalDate?, t: java.time.LocalDateTime?) = d?.toString() ?: t!!.atZone(p.zone).toInstant().toString()
            return SeriesDateJson(day.toString(), whole.on(day).dateKey, iso(p.startDate, p.start), iso(p.endDate, p.end), o?.event, true.takeIf { o != null && o.event == null },
                whole.repeat!!.times?.let { n -> n - whole.repeat.days(whole.first).takeWhile { it < day }.count() }, true.takeIf { day == first },
                o?.takeIf { it.event != null && (it.extra.isNotEmpty() || it.off.isNotEmpty()) }?.let { d -> invited(guests(e).map { it.party }, d).map { PartyJson(it.email, it.name) } }, true.takeIf { whole.repeat.endsOn(whole.first, day) })
        }
        val coming = whole.repeat!!.days(whole.first).filter { it.toString() !in own }.dropWhile { end(whole.on(it)) <= now() }.take(COMING)
        return (coming.toList() + own.keys.map(LocalDate::parse)).sorted().map(::json)
    }

    /** The date of [e] that [invite], a copy in Sent of one date's REQUEST or CANCEL, is about: its key, and how it was last changed on its own, if it still is (#567). */
    internal fun dateOf(e: OrganisedEventNode, invite: Invitation): Pair<String, OneDate?>? {
        val whole = whole(e) ?: return null
        val key = dateOfSeries(invite.recurrenceId ?: return null, invite.timezones, whole.zone, whole.allDay) ?: return null
        return key to dates(e).firstOrNull { whole.on(LocalDate.parse(it.day)).dateKey == key }
    }

    /** [e]'s guests with their answers for one date, [key], [own] as it was changed. */
    internal fun guestsFor(e: OrganisedEventNode, key: String, own: OneDate): List<Guest> = guests(e).let { all ->
        all.filter { Invites.normal(it.email) !in own.off }.map { it.copy(answer = answer(it, key, own), dates = emptyList()) } + own.extra.map { it.guest }.filter { !it.party.among(all.map { g -> g.party }) }
    }

    /**
     * Whether [invite], a copy of a REQUEST for the date [own] with another SEQUENCE than its last change, says all of it: guests were only
     * taken off it since (#619), which sends the others nothing, or it went to one of them with a change of the whole. No newer copy says who is invited.
     */
    internal fun stillSays(e: OrganisedEventNode, invite: Invitation, own: OneDate): Boolean {
        if (own.event == null || invite.sequence < (own.askedAt ?: 0)) return false
        val said = Planned.of(invite) ?: return false
        return said.event() == whole(e)?.on(LocalDate.parse(own.day), own.event)?.event() && invited(guests(e).map { it.party }, own).all { it.among(said.guests) }
    }

    /** The SEQUENCE of [e]'s last version that was sent as a whole: its newest invitation's, whatever dates were changed since (#567). */
    fun wholeSequence(e: OrganisedEventNode): Long = whole(e)?.sequence ?: e.sequence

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
            // A date cancelled, or asked for again, by this version, or one they are off (#619): what was said of it before doesn't count (#567).
            val again = dates(e).firstOrNull { it.day == e.about && (it.event == null || it.askedAt == e.sequence) }?.let { whole(e)?.on(LocalDate.parse(it.day))?.dateKey }
            val whole = whole(e)
            e.copy(guests = JSON.writeValueAsString(guests(e).map { g -> counted[Invites.normal(g.email)]?.let { c -> c.copy(email = g.email, name = g.name, dates = c.dates.filter { it.date != again && it.date !in offDates(e, g) && !(whole != null && over(whole, it.date)) }) } ?: g }))
        }
        // Until it is kept: the disk may be full.
        maybeGone[p.attempt.id] = p.attempt
        val saved = next.copy(dates = now?.let { withCounted(dates(next), dates(it)) } ?: next.dates)
        store.transaction {
            store.saveOrganisedEvent(saved)
            // Again: another try of it that didn't go may have dropped it meanwhile.
            store.saveEventTry(p.attempt)
            store.dropEventTriesBefore(e.id, e.sequence)
        }
        maybeGone -= p.attempt.id
        if (now != null) store.changes.publish(Changes.Kind.ANSWERS, setOf(next.id))
        saved
    }

    /** [dates] with what guests of one alone (#619) answered while it went, as [counted] has it; null for none. */
    private fun withCounted(dates: List<OneDate>, counted: List<OneDate>): String? = dates.map { d ->
        val those = counted.firstOrNull { it.day == d.day }?.extra.orEmpty()
        d.copy(extra = d.extra.map { x -> those.firstOrNull { it.askedAt == x.askedAt && it.guest.party.same(x.guest.party) }?.let { x.copy(guest = it.guest.copy(email = x.guest.email, name = x.guest.name)) } ?: x })
    }.takeIf { it.isNotEmpty() }?.let(JSON::writeValueAsString)

    /** [owed], of [e]'s last change, has gone. */
    fun told(e: OrganisedEventNode, owed: Owed): Unit = synchronized(counting) {
        store.organisedEvent(e.id)?.takeIf { it.sequence == e.sequence }?.let { store.saveOrganisedEvent(if (owed.mail == null) it.copy(untold = null) else it.copy(dateMails = mailsJson(dateMailsOf(it) - owed.mail))) }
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
        // Everyone asked again for all of it (after a move or a cancellation of the whole, or a change of one date, that may have gone): said as all of it, not as one date's.
        if (next.about != null && next.askedAt != next.sequence) return dateMessage(asked, planned, next, sendId, retry)
        val ended = next.endedFrom?.let(LocalDate::parse)
        val split = next.splitAt?.let { LocalDate.parse(JSON.readValue<SplitAt>(it).day) }
        val kind = if (cancelled(next)) InviteRequest.Kind.CANCELLED else if (ended != null) (if (split != null) InviteRequest.Kind.SPLIT else InviteRequest.Kind.ENDED) else if (next.sequence == 0L) InviteRequest.Kind.NEW else InviteRequest.Kind.CHANGED
        val gone = oneDates(next.endedMoved).map { planned.on(LocalDate.parse(it.day), it.event!!) }
        return message(asked, withDates(planned, dates(next)).copy(gone = gone, splitAt = split), kind, next.calendar, sendId, retry, from = ended)
    }

    /** The version [next] of [whole], about one date alone (#567), as its message. */
    private fun dateMessage(asked: SendRequest, whole: Planned, next: OrganisedEventNode, sendId: String, retry: Boolean): SendRequest {
        next.dateMail?.let { return message(asked, next.account, JSON.readValue<DateMail>(it), sendId, retry) }
        val day = LocalDate.parse(next.about)
        val set = dates(next).first { it.day == next.about }.event
        // Sent as the whole event, a cancelled date is one it no longer has: a REQUEST.
        val mail = message(asked, set?.let { whole.on(day, it) } ?: next.oneDate?.let(Planned::of) ?: whole.on(day), if (set == null) InviteRequest.Kind.DATE_CANCELLED else InviteRequest.Kind.DATE_CHANGED, next.oneDate ?: next.calendar, sendId, retry, cancel = set == null && next.oneDate != null)
        // To the series' guests, who are all sent it; its words name the date's own (#619).
        val named = set?.let { whole.on(day, it).copy(guests = invited(whole.guests, dates(next).first { d -> d.day == next.about })) } ?: return mail
        return mail.copy(text = InviteRequest.text(named, InviteRequest.Kind.DATE_CHANGED), html = InviteRequest.html(named, InviteRequest.Kind.DATE_CHANGED))
    }

    private fun addressed(guests: List<Party>): String = guests.joinToString(", ") { a -> a.name?.let { "\"${it.replace("\\", "").replace("\"", "")}\" <${a.email}>" } ?: a.email }

    /** Those of [guests] a cancellation goes to: not one whose address was read wrongly (#599), which nothing is sent to, and which can't be typed again there. */
    private fun told(guests: List<Party>) = guests.filterNot { Misread.looksSo(it.email) }

    /** [p] as the message [kind] says, with [calendar], to its guests, sent as [sendId]. */
    private fun message(asked: SendRequest, p: Planned, kind: InviteRequest.Kind, calendar: String, sendId: String, retry: Boolean, cancel: Boolean = kind.cancels, from: LocalDate? = null): SendRequest {
        val to = if (cancel) told(p.guests).ifEmpty { throw SendRefusedException(NO_ONE) } else p.guests
        return asked.copy(
            to = addressed(to),
            cc = null,
            bcc = null,
            subject = InviteRequest.subject(p, kind, from),
            text = InviteRequest.text(p, kind, from),
            html = InviteRequest.html(p, kind, from),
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

    /** The UID of the event the page's send [sendId] invites to. */
    private fun uidOf(sendId: String?, account: String): String = "$sendId@${Ids.emailOf(account).substringAfter('@')}"

    /** The meeting [asked] and [e] set, SEQUENCE 0: checked, and refused in words. */
    private fun planned(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Planned {
        val email = Ids.emailOf(account)
        val summary = e.summary.replace(Regex("\\s+"), " ").trim().take(MAX_SUMMARY).ifEmpty { throw SendRefusedException("Add what the meeting is, so nothing was sent.") }
        // By any name Java has, with a slash or not (CET, EST5EDT), or an offset (GMT+10:00): an event's own zone comes back from the page by its name (#577, #585).
        val zone = e.zone?.trim()?.let { runCatching { ZoneId.of(it) }.getOrNull() } ?: here()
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
            uid = asked.change?.let { store.organisedEvent(it.event)?.uid } ?: uidOf(asked.sendId, account),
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

    /** [e]'s guests. One an older Mail kept twice, their domain written both ways, is one, as they answered last (#603). */
    fun guests(e: OrganisedEventNode): List<Guest> = runCatching { JSON.readValue<List<Guest>>(e.guests) }.getOrDefault(emptyList())
        .groupingBy { SmtpAddress.compared(it.email) }.reduce { _, a, b -> if (answeredAt(b) > answeredAt(a)) b.copy(email = a.email, name = a.name ?: b.name) else a }.values.toList()

    /** When [g] last answered, for all of it or one date; 0: not yet. */
    private fun answeredAt(g: Guest): Long = maxOf(g.at ?: 0, g.dates.maxOfOrNull { it.at } ?: 0)

    /** A message's reply: its answers ([ReplyCalendar.read]), the address it came from, and its time; or null for none. */
    private data class SeenReply(val replies: List<ReplyCalendar>, val from: String?, val at: Long)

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
            ReplyCalendar.read(bytes).ifEmpty { null }?.let { r -> return SeenReply(r, m.fromEmail, m.at ?: 0).also { seen[m.id] = it } to true }
        }
        if (all) seen[m.id] = null
        return null to all
    }

    /** Whether [from] is a calendar service's own address, which it sends its users' answers from: Zoho Calendar's, by region (noreply@eu-sender.zohocalendar.com). Google's and Microsoft's come from the guest's. */
    private fun answersForGuests(from: String): Boolean = from.lowercase(Locale.ROOT).let { it.substringBeforeLast('@') == "noreply" && ".${it.substringAfterLast('@')}".endsWith(".zohocalendar.com") }

    /** What a reply says of a guest: their own answer, which counts; or that it was passed on, which doesn't. */
    internal enum class Said { ANSWER, PASSED_ON, FOR_GUEST }

    /**
     * What a reply says of guest [guest]: their [answer] ([Said.ANSWER], the one that counts), or that they passed the
     * invitation on to [delegate] ([Said.PASSED_ON]), or the delegate's own answer for them ([Said.FOR_GUEST], shown, not
     * counted). [line]: the reply's ATTENDEE line it goes by. [date]: the one date of a repeating event it is about (#242).
     */
    internal data class Heard(val guest: Int, val said: Said, val line: Attendee, val answer: Answer?, val delegate: Party?, val date: String? = null)

    /** Whether [reply], which doesn't say which version it answers, is to one at the time [now] is at: guests are asked again only when that changes ([Planned.time]). */
    private fun atItsTime(reply: ReplyCalendar, now: Planned?): Boolean {
        // Anyone's to write: a DURATION may be past any date there is.
        val (start, end) = runCatching { Invitation.times(reply.event ?: return false, reply.zones, here()) }.getOrNull() ?: return false
        return now != null && listOf(start, end).map { it.date ?: it.instant } == now.time.take(2)
    }

    /** [atItsTime] for all of [e]: of a repeating one, how it repeats is its time too, so a reply that doesn't say the same rule isn't known to be to this one. */
    private fun atItsTime(e: OrganisedEventNode, reply: ReplyCalendar): Boolean {
        if (reply.event == null) return false
        fun rule(event: Component?) = event?.first("RRULE")?.value?.trim()?.uppercase(Locale.ROOT)?.split(';')?.toSet()
        return atItsTime(reply, whole(e)) && rule(reply.event) == rule(Invitation.read(e.calendar.toByteArray(), here())?.event)
    }

    /** [atItsTime] for the date of [e] replies name [key], [own] as it was changed on its own; never to one [e] no longer has, though it was at that time of day. */
    private fun atItsTime(e: OrganisedEventNode, reply: ReplyCalendar, key: String, own: OneDate?): Boolean {
        val whole = whole(e.takeIf { reply.event != null } ?: return false) ?: return false
        val day = own?.let { LocalDate.parse(it.day) } ?: if ('T' !in key) LocalDate.parse(key) else Instant.parse(key).atZone(whole.zone).toLocalDate()
        if (!atItsTime(reply, own?.event?.let { whole.on(day, it) } ?: whole.on(day))) return false
        return whole.on(day).dateKey == key && whole.repeat?.days(whole.first)?.firstOrNull { it >= day } == day
    }

    /**
     * The ATTENDEE line of [reply] that is its sender's own. Some calendar services send a guest's answer from an address of
     * theirs ([answersForGuests], #804): then the one guest who answers, the organiser's line aside; none where several do, in
     * one of [r]'s answers or between them, as whose answer it is can't be told.
     */
    private fun lineOf(e: OrganisedEventNode, r: SeenReply, reply: ReplyCalendar): Attendee? {
        val from = r.from ?: return null
        reply.attendees.firstOrNull { Invites.normal(it.party.email) == Invites.normal(from) }?.let { return it }
        if (!answersForGuests(from)) return null
        val organiser = setOfNotNull(Ids.emailOf(e.account), whole(e)?.organizer?.email).map(Invites::normal)
        fun answering(a: ReplyCalendar) = a.attendees.filter { it.partstat != "NEEDS-ACTION" && Invites.normal(it.party.email) !in organiser }
        return answering(reply).firstOrNull()?.takeIf { r.replies.flatMap(::answering).distinctBy { Invites.normal(it.party.email) }.size == 1 }
    }

    /**
     * What [reply], one of [r]'s answers, says of [e]'s [guests], by the From rule: only the ATTENDEE line whose address is the one the reply came
     * from is read, or the one guest a calendar service answers for ([lineOf]). A guest's own line gives their answer; a guest's PARTSTAT=DELEGATED, and a delegate's own line
     * naming a guest in DELEGATED-FROM, only who it went to. A reply from anyone else for a guest (a forward, a line for
     * another guest) says nothing. One about a single date of a repeating event (#242) is an answer for that date alone;
     * passed on for one, it says nothing.
     */
    private fun heard(e: OrganisedEventNode, guests: List<Guest>, r: SeenReply, reply: ReplyCalendar): Heard? {
        if (reply.uid != e.uid) return null
        val line = lineOf(e, r, reply) ?: return null
        val from = Invites.normal(line.party.email)
        // The series' own come first in [guests] ([people]).
        val series = guests(e).size
        val asked = reply.sequence >= (e.askedAt ?: e.sequence)
        fun guest(email: String) = guests.take(series).indexOfFirst { Invites.normal(it.email) == Invites.normal(email) }.takeIf { it >= 0 }
        /** The first address of a DELEGATED-TO or DELEGATED-FROM, with the name the reply gives it, if any. */
        fun named(param: String?): Party? {
            val email = param?.split(',')?.firstNotNullOfOrNull { Invitation.address(it.trim().trim('"')) } ?: return null
            return reply.attendees.firstOrNull { Invites.normal(it.party.email) == Invites.normal(email) }?.party ?: Party(email, null)
        }
        val own = guest(from)
        val id = reply.recurrenceId
        val event = id?.let { Invitation.read(e.calendar.toByteArray(), here()) }
        if (id != null && event?.recurring == true) {
            val date = dateOfSeries(id, reply.zones, Planned.of(event)?.zone ?: event.start.zone ?: here(), event.allDay) ?: return null
            // Changed on its own since, an answer to it as it was doesn't count; nor any to one cancelled (#567).
            val alone = ownDate(e, date)
            val now = atItsTime(e, reply, date, alone)
            // Invited to it alone (#619): asked when they were.
            val extra = if (own != null || alone?.event == null) -1 else extras(e).indexOfFirst { (d, x) -> d.day == alone.day && Invites.normal(x.guest.email) == from && (now || reply.sequence >= x.askedAt) }
            if (extra >= 0) return Heard(series + extra, Said.ANSWER, line, Answer.ofPartstat(line.partstat) ?: return null, null, date)
            if (!(asked || now) || from in alone?.off.orEmpty()) return null
            if (alone != null && (alone.event == null || (!now && reply.sequence < (alone.askedAt ?: 0)))) return null
            // Nor to one it no longer has, cancelled with all after a date (#617).
            if (over(e, date)) return null
            return Heard(own ?: return null, Said.ANSWER, line, Answer.ofPartstat(line.partstat) ?: return null, null, date)
        }
        if (!asked && !atItsTime(e, reply)) return null
        if (own != null) {
            if (line.partstat == "DELEGATED") return named(line.prop.param("DELEGATED-TO"))?.let { Heard(own, Said.PASSED_ON, line, null, it) }
            return Answer.ofPartstat(line.partstat)?.let { Heard(own, Said.ANSWER, line, it, null) }
        }
        val forGuest = named(line.prop.param("DELEGATED-FROM"))?.let { guest(it.email) } ?: return null
        return Heard(forGuest, Said.FOR_GUEST, line, Answer.ofPartstat(line.partstat), line.party)
    }

    /** What [count] found: [read] false when a calendar file couldn't be read now; else the event as kept after, and what it heard, answer by answer, if [m] answers one. */
    internal class Count(val read: Boolean, val event: OrganisedEventNode? = null, val heard: List<Heard> = emptyList())

    /** Event writes, one at a time: each reads the guests as kept and writes them back. */
    private val counting = Any()

    /**
     * Counts [m]'s reply, if it is one to an event [m]'s account organised here (its files opened by [open]): the
     * guest's answer kept, the newest of theirs counting, and who it was passed on to, if it was. One that answers all of a
     * repeating event and single dates too (#576) counts as replies of their own would, the whole's first.
     */
    internal fun count(m: MessageNode, files: List<AttachmentNode>, open: (AttachmentNode) -> Path? = fileOf): Count {
        val (r, read) = replyIn(m, files, open)
        if (r == null) return Count(read)
        val id = OrganisedEventNode.idOf(m.account, r.replies.first().uid)
        synchronized(counting) {
            val e = store.organisedEvent(id) ?: return Count(true)
            val series = guests(e).size
            val guests = people(e).toMutableList()
            val was = guests.toList()
            val alone = askedAlone(e)
            // Those after the first are for single dates; where the event has none (it doesn't repeat), the first is the answer.
            val all = r.replies.mapNotNull { reply -> heard(e, guests, r, reply)?.takeIf { it.date != null || reply === r.replies.first() }?.also { h ->
                val g = guests[h.guest]
                guests[h.guest] = if (h.guest < series) said(g, h, alone - offDates(e, g), r, reply, m) else if (g.at != null && g.at > r.at) g else g.copy(answer = h.answer!!.json, at = r.at, message = m.id)
            } }
            if (guests == was) return Count(true, e, all)
            val alones = guests.drop(series).iterator()
            val kept = e.copy(guests = JSON.writeValueAsString(guests.take(series)), dates = if (guests.size == series) e.dates else JSON.writeValueAsString(dates(e).map { d -> d.copy(extra = d.extra.map { it.copy(guest = alones.next()) }) }))
            // The window told, so a banner on its Sent copy shows it without being opened again.
            runCatching { store.saveOrganisedEvent(kept) }.onSuccess { store.changes.publish(Changes.Kind.ANSWERS, setOf(kept.id)) }
            return Count(true, kept, all)
        }
    }

    /** The dates of [e] that [g], a guest of the series, was taken off (#619), as replies name them. */
    private fun offDates(e: OrganisedEventNode, g: Guest): Set<String> =
        dates(e).filter { Invites.normal(g.email) in it.off }.ifEmpty { return emptySet() }.let { off -> whole(e)?.let { w -> off.map { w.on(LocalDate.parse(it.day)).dateKey }.toSet() }.orEmpty() }

    /** [g] once [h], heard in [reply] on [m], is counted; [alone], the dates asked for on their own ([askedAlone]). */
    private fun said(g: Guest, h: Heard, alone: Map<String, Long>, r: SeenReply, reply: ReplyCalendar, m: MessageNode): Guest {
        if (h.said != Said.ANSWER) return if ((g.delegatedAt != null && g.delegatedAt > r.at) || g.delegate == h.delegate) g else g.copy(delegate = h.delegate, delegatedAt = r.at)
        if (h.date != null) return dated(g, DateAnswer(h.date, h.answer!!.json, r.at, m.id), h.date in alone)
        val all = if ((g.at != null && g.at > r.at) || (g.answer == h.answer!!.json && g.message == m.id)) g else g.copy(answer = h.answer.json, at = r.at, message = m.id, dates = g.dates.filter { it.at > r.at || it.date in alone })
        // To a version that had such a date as it is, it answers that date too.
        return alone.filterValues { it <= reply.sequence }.keys.fold(all) { had, date -> dated(had, DateAnswer(date, h.answer!!.json, r.at, m.id), alone = true) }
    }

    /** Those invited to one date of [e] alone (#619), in order, each with the date. */
    private fun extras(e: OrganisedEventNode): List<Pair<OneDate, Extra>> = dates(e).flatMap { d -> d.extra.map { d to it } }

    /** Everyone whose answers count for [e]: its guests, then those of one date alone ([extras]). */
    private fun people(e: OrganisedEventNode): List<Guest> = guests(e) + extras(e).map { it.second.guest }

    /** The date of [e] replies name [key], as it was changed or cancelled on its own (#567); null when it wasn't. */
    private fun ownDate(e: OrganisedEventNode, key: String): OneDate? =
        dates(e).takeIf { it.isNotEmpty() }?.let { dates -> whole(e)?.let { w -> dates.firstOrNull { w.on(LocalDate.parse(it.day)).dateKey == key } } }

    /** When the date of [e] replies name [key] is now, as they name one: [key], unless it was moved on its own (#567). */
    private fun dateNow(e: OrganisedEventNode, key: String): String = ownDate(e, key)?.let { d -> d.event?.let { whole(e)?.on(LocalDate.parse(d.day), it)?.dateKey } } ?: key

    /** The dates of [e] its guests were asked for on their own (#567), as replies name them, and the SEQUENCE each was asked at. */
    private fun askedAlone(e: OrganisedEventNode): Map<String, Long> {
        val asked = dates(e).filter { it.event != null && it.askedAt != null }.ifEmpty { return emptyMap() }
        val whole = whole(e) ?: return emptyMap()
        return asked.associate { whole.on(LocalDate.parse(it.day)).dateKey to it.askedAt!! }
    }

    /**
     * [g] with their answer for one date of a repeating event (#242): the newest for it, unless they have answered for all
     * of it since; [alone], asked for on its own ([askedAlone]), whatever they said of all of it. The [MOST_DATES] latest at most.
     */
    private fun dated(g: Guest, a: DateAnswer, alone: Boolean): Guest {
        val was = g.dates.firstOrNull { it.date == a.date }
        if ((!alone && g.at != null && g.at > a.at) || (was != null && (was.at > a.at || was == a))) return g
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
        val h = c.heard.firstOrNull() ?: return null
        val dates = c.heard.drop(1).mapNotNull { d -> d.date?.let { DateAnswerJson(dateNow(e, it), d.answer!!.json) } }
        val g = people(e)[h.guest]
        val name = h.line.party.name ?: m.fromName?.takeIf { it.isNotBlank() && m.fromEmail?.let(::answersForGuests) != true }
        return e to when (h.said) {
            Said.ANSWER -> ReplyJson(g.email, name ?: g.name, h.answer!!.json, date = h.date?.let { dateNow(e, it) }, dates = dates)
            Said.PASSED_ON -> ReplyJson(g.email, name ?: g.name, null, passedTo = h.delegate!!.let { PartyJson(it.email, it.name) }, dates = dates)
            Said.FOR_GUEST -> ReplyJson(h.line.party.email, name, h.answer?.json, answeredFor = PartyJson(g.email, g.name))
        }
    }

    /**
     * The organiser's own copy of [e], for the desktop's calendar app: the REQUEST as sent, as PUBLISH ([Publish]); who
     * was invited is said in its description, and in that of a date changed on its own, who was to that date (#619).
     */
    fun publish(e: OrganisedEventNode): String {
        val cal = ICalendar.parse(e.calendar.toByteArray(StandardCharsets.UTF_8)) ?: throw IllegalStateException("not a calendar")
        fun note(guests: List<Party>) = guests.joinToString(", ") { it.name ?: it.email }.takeIf { it.isNotEmpty() }?.let { "Invited: $it" }
        val people = guests(e).map { it.party }
        val zones = Invitation.zonesOf(cal)
        return Publish.of(cal, note(people), now()) { c ->
            val date = c.first("RECURRENCE-ID")?.let { id -> whole(e)?.let { dateOfSeries(id, zones, it.zone, it.allDay) } }
            note(invited(people, date?.let { ownDate(e, it) }))
        }
    }

    private fun day(s: String?): LocalDate? = s?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year in 1900..2999 }
    private fun time(s: String?): LocalTime? = s?.trim()?.let { runCatching { LocalTime.parse(it) }.getOrNull() }?.withSecond(0)?.withNano(0)

    companion object {
        private val JSON = jacksonObjectMapper()
        /** What a version that cancels its event says ([EventTryNode.said]). */
        private const val CANCELLING = "cancel"
        private const val UNREADABLE = "Mail can't read this invitation any more, so nothing was sent."
        private const val NO_ONE = "Mail read the letters of every guest's address wrongly, so there is no one to tell and nothing was sent. Change the event and type them again, then cancel it."
        const val MAX_SUMMARY = 500
        const val MAX_TEXT = 2000
        const val MAX_NOTE = 20_000
        const val MAX_GUESTS = 100
        /** The dates of a repeating event the banner offers to change on their own ([seriesDates]). */
        const val COMING = 52
        /** The single dates of a repeating event one guest's answers are kept for ([dated]). */
        internal const val MOST_DATES = 100
        /** The calendar parts read for replies at a time ([countReplies]), and at most when a banner asks ([current]). */
        const val BATCH = 50
        private const val SEEN_KEPT = 4000
        /** Replies are looked for from a little before the send: a server's clock can be behind this computer's. */
        private const val CLOCKS = 10 * 60_000L
    }
}
