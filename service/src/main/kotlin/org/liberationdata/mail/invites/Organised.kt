package org.liberationdata.mail.invites

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.addressed
import org.liberationdata.mail.store.AttachmentNode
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
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Collections
import java.util.Locale

/*
 * Invitations sent from Mail (#238): GNOME Calendar can't send them, so Mail does. The page gives the meeting as the
 * person set it ([NewEvent]); the service writes the mail and its REQUEST ([InviteRequest]), sends it as any message
 * (the Outbox, Undo, OnceOutbox), keeps the event ([OrganisedEventNode]) once it has gone, follows the guests' replies,
 * and makes the organiser's own copy for their calendar app ([publish]).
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
)

/** A guest of an event organised here, and their answer as their replies say it (accepted, tentative, declined; null: none yet). */
data class Guest(val email: String, val name: String?, val answer: String? = null, val at: Long? = null, val message: String? = null)

/** A guest as the banner shows them. */
data class GuestJson(val email: String, val name: String?, val answer: String?)

/** A reply to an event organised here, as its banner shows it: who, and what they answered. */
data class ReplyJson(val email: String, val name: String?, val answer: String)

/** A METHOD:REPLY's event: what Mail reads of a guest's answer. */
data class ReplyCalendar(val uid: String, val sequence: Long, val attendees: List<Attendee>) {
    companion object {
        fun read(bytes: ByteArray): ReplyCalendar? = runCatching {
            val cal = ICalendar.parse(bytes) ?: return null
            if (cal.first("METHOD")?.value?.trim()?.uppercase(Locale.ROOT) != "REPLY") return null
            val event = cal.children("VEVENT").firstOrNull() ?: return null
            val uid = event.first("UID")?.value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            ReplyCalendar(
                uid = uid,
                sequence = event.first("SEQUENCE")?.value?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                attendees = event.all("ATTENDEE").mapNotNull { a ->
                    val email = Invitation.address(a.value) ?: return@mapNotNull null
                    val name = a.param("CN")?.trim()?.takeIf { it.isNotEmpty() && !it.equals(email, ignoreCase = true) }
                    Attendee(Party(email, name), a.param("PARTSTAT")?.uppercase(Locale.ROOT) ?: "NEEDS-ACTION", a)
                },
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
) {
    /**
     * The send that invites [asked]'s To to [e], from the account it names ([organizerName] its name, if Mail has one),
     * and the event to keep once it has gone. Refused in words when it can't be sent as asked. The UID is made from the
     * send id, so every try of one press is the same invitation.
     */
    fun plan(asked: SendRequest, e: NewEvent, account: String, organizerName: String?, own: Set<String>): Pair<SendRequest, OrganisedEventNode> {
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
        val planned = Planned(
            uid = "${asked.sendId}@${email.substringAfter('@')}",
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
        )
        val calendar = InviteRequest.request(planned, now())
        val sent = asked.copy(
            to = guests.joinToString(", ") { a -> a.name?.let { "\"${it.replace("\\", "").replace("\"", "")}\" <${a.email}>" } ?: a.email },
            cc = null,
            bcc = null,
            subject = InviteRequest.subject(planned),
            text = InviteRequest.text(planned),
            html = InviteRequest.html(planned),
            inReplyTo = null,
            account = email,
            draft = null,
            attachments = emptyList(),
            calendar = calendar,
            calendarMethod = "REQUEST",
            calendarFile = true,
        )
        val kept = OrganisedEventNode(
            id = OrganisedEventNode.idOf(account, planned.uid),
            account = account,
            uid = planned.uid,
            sequence = planned.sequence,
            calendar = calendar,
            guests = JSON.writeValueAsString(planned.guests.map { Guest(it.email, it.name) }),
            sendId = asked.sendId!!,
            sentAt = now().toEpochMilli(),
        )
        return sent to kept
    }

    fun guests(e: OrganisedEventNode): List<Guest> = runCatching { JSON.readValue<List<Guest>>(e.guests) }.getOrDefault(emptyList())

    /** A message's reply: its event's UID, the address it came from, and its time; or null for none. */
    private data class SeenReply(val reply: ReplyCalendar, val from: String?, val at: Long)

    /** [SeenReply] by message: a message's files don't change. Null for one with none; at most [SEEN_KEPT]. */
    private val seen: MutableMap<String, SeenReply?> = Collections.synchronizedMap(object : LinkedHashMap<String, SeenReply?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SeenReply?>?) = size > SEEN_KEPT
    })

    private fun replyIn(m: MessageNode, files: List<AttachmentNode>): SeenReply? {
        synchronized(seen) { if (seen.containsKey(m.id)) return seen[m.id] }
        var all = true
        for (a in files.filter(Invites::calendarFile).take(4)) {
            val bytes = runCatching { fileOf(a)?.let { p -> Files.newInputStream(p).use { it.readNBytes(ICalendar.MOST_BYTES + 1) } } }.getOrNull()
            if (bytes == null) { all = false; continue }
            ReplyCalendar.read(bytes)?.let { r -> return SeenReply(r, m.fromEmail, m.at ?: 0).also { seen[m.id] = it } }
        }
        // One whose file couldn't be read now is looked at again next time.
        if (all) seen[m.id] = null
        return null
    }

    /**
     * The guest whose answer [r] gives, as [e]'s guests: only the ATTENDEE line whose address is the one the reply came
     * from, and only one of the guests'. A reply from anyone else for that guest (a delegate, a forward) changes nothing.
     */
    private fun answerOf(e: OrganisedEventNode, guests: List<Guest>, r: SeenReply): Pair<Int, Answer>? {
        if (r.reply.uid != e.uid || r.reply.sequence < e.sequence) return null
        val from = r.from?.let(Invites::normal) ?: return null
        val line = r.reply.attendees.firstOrNull { Invites.normal(it.party.email) == from } ?: return null
        val answer = Answer.ofPartstat(line.partstat) ?: return null
        val i = guests.indexOfFirst { Invites.normal(it.email) == from }
        return if (i < 0) null else i to answer
    }

    /**
     * [e] with its guests' answers as the replies that came since it was sent say them (among the account's latest
     * [REPLIES] calendar parts since then, fetched if need be), the newest reply of each guest counting; kept if changed.
     */
    fun withAnswers(e: OrganisedEventNode): OrganisedEventNode {
        val files = store.calendarFilesSince(e.account, e.sentAt - CLOCKS, REPLIES).groupBy { it.messageId }
        if (files.isEmpty()) return e
        val messages = store.messages(files.keys).associateBy { it.id }
        val guests = guests(e).toMutableList()
        var changed = false
        for ((id, list) in files) {
            val m = messages[id] ?: continue
            val r = replyIn(m, list) ?: continue
            val (i, answer) = answerOf(e, guests, r) ?: continue
            val g = guests[i]
            if (g.at != null && g.at > r.at) continue
            if (g.answer == answer.json && g.message == id) continue
            guests[i] = g.copy(answer = answer.json, at = r.at, message = id)
            changed = true
        }
        if (!changed) return e
        val next = e.copy(guests = JSON.writeValueAsString(guests))
        runCatching { store.saveOrganisedEvent(next) }
        return next
    }

    /** The reply on [m], if it answers an event [m]'s account organised here: who, and their answer, that event kept up to date. */
    fun reply(m: MessageNode, files: List<AttachmentNode>): Pair<OrganisedEventNode, ReplyJson>? {
        val r = replyIn(m, files) ?: return null
        val e = store.organisedEvent(OrganisedEventNode.idOf(m.account, r.reply.uid)) ?: return null
        val (i, answer) = answerOf(e, guests(e), r) ?: return null
        val kept = withAnswers(e)
        val g = guests(kept)[i]
        val line = r.reply.attendees.first { Invites.normal(it.party.email) == Invites.normal(g.email) }
        return kept to ReplyJson(g.email, line.party.name ?: m.fromName?.takeIf { it.isNotBlank() } ?: g.name, answer.json)
    }

    /**
     * The organiser's own copy of [e], for the desktop's calendar app: the REQUEST as sent, METHOD:PUBLISH and a new
     * DTSTAMP, the same UID and SEQUENCE, no ATTENDEE (PUBLISH has none, RFC 5546 §3.2.1), so a calendar adds it as the
     * person's own event, not an invitation to answer; who was invited is said in its description instead.
     */
    fun publish(e: OrganisedEventNode): String {
        val cal = ICalendar.parse(e.calendar.toByteArray(StandardCharsets.UTF_8)) ?: throw IllegalStateException("not a calendar")
        val invited = guests(e).joinToString(", ") { it.name ?: it.email }
        val lines = buildList {
            add("BEGIN:VCALENDAR")
            for (p in cal.props) add(if (p.name == "METHOD") "METHOD:PUBLISH" else p.line)
            for (c in cal.children) {
                if (c.name != "VEVENT") { addAll(c.lines()); continue }
                add("BEGIN:VEVENT")
                val note = c.first("DESCRIPTION")?.value?.let(ICalendar::text)
                for (p in c.props) when (p.name) {
                    "ATTENDEE", "DESCRIPTION" -> {}
                    "DTSTAMP" -> add("DTSTAMP:${STAMP.format(now())}")
                    "ORGANIZER" -> {
                        add(p.line)
                        listOfNotNull(note, "Invited: $invited".takeIf { invited.isNotEmpty() }).joinToString("\n\n").takeIf { it.isNotEmpty() }
                            ?.let { add("DESCRIPTION:${ICalendar.escape(it)}") }
                    }
                    else -> add(p.line)
                }
                c.children.forEach { addAll(it.lines()) }
                add("END:VEVENT")
            }
            add("END:VCALENDAR")
        }
        return ICalendar.write(lines)
    }

    private fun day(s: String?): LocalDate? = s?.trim()?.let { runCatching { LocalDate.parse(it) }.getOrNull() }?.takeIf { it.year in 1900..2999 }
    private fun time(s: String?): LocalTime? = s?.trim()?.let { runCatching { LocalTime.parse(it) }.getOrNull() }?.withSecond(0)?.withNano(0)

    companion object {
        private val JSON = jacksonObjectMapper()
        private val STAMP = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
        const val MAX_SUMMARY = 500
        const val MAX_TEXT = 2000
        const val MAX_NOTE = 20_000
        const val MAX_GUESTS = 100
        /** The most calendar parts looked through for replies, newest first. */
        const val REPLIES = 200
        private const val SEEN_KEPT = 4000
        /** Replies are looked for from a little before the send: a server's clock can be behind this computer's. */
        private const val CLOCKS = 10 * 60_000L
    }
}
