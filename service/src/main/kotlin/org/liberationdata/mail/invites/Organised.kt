package org.liberationdata.mail.invites

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.liberationdata.mail.gmail.Ids
import org.liberationdata.mail.gmail.SendRefusedException
import org.liberationdata.mail.gmail.SendRequest
import org.liberationdata.mail.gmail.addressed
import org.liberationdata.mail.store.AttachmentNode
import org.liberationdata.mail.store.Changes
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

/*
 * Invitations sent from Mail (#238): GNOME Calendar can't send them, so Mail does. The page gives the meeting as the
 * person set it ([NewEvent]); the service writes the mail and its REQUEST ([InviteRequest]), sends it as any message
 * (the Outbox, Undo, OnceOutbox), keeps the event ([OrganisedEventNode]) once it has gone, counts the guests' replies
 * as they arrive ([countReplies], [GuestReplies]), and makes the organiser's own copy for their calendar app ([publish]).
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

/**
 * A guest of an event organised here, and their answer as their own replies say it (accepted, tentative, declined; null:
 * none yet), [at] the time of the reply that said it, [message] its message. [delegate]: who they passed it on to, as
 * their reply or the delegate's says (#244), which counts for nothing. Kept as JSON: one an older Mail wrote has no
 * [delegate], read as none.
 */
data class Guest(
    val email: String,
    val name: String?,
    val answer: String? = null,
    val at: Long? = null,
    val message: String? = null,
    val delegate: Party? = null,
    val delegatedAt: Long? = null,
)

/** A guest as the banner shows them: [passedTo], who they passed the invitation on to, if they did. */
data class GuestJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null)

/**
 * A reply to an event organised here, as its banner shows it: who, and what they answered. A guest passing it on:
 * [passedTo], no answer. A delegate answering for a guest: their own address and answer, [answeredFor] the guest; it
 * isn't counted.
 */
data class ReplyJson(val email: String, val name: String?, val answer: String?, val passedTo: PartyJson? = null, val answeredFor: PartyJson? = null)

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
    /** Only the files already on disk: what a banner reads replies from ([current]). */
    private val onDisk: (AttachmentNode) -> Path? = fileOf,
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
     * counted). [line]: the reply's ATTENDEE line it goes by.
     */
    internal data class Heard(val guest: Int, val said: Said, val line: Attendee, val answer: Answer?, val delegate: Party?)

    /**
     * What [r] says of [e]'s [guests], by the From rule: only the ATTENDEE line whose address is the one the reply came
     * from is read. A guest's own line gives their answer; a guest's PARTSTAT=DELEGATED, and a delegate's own line
     * naming a guest in DELEGATED-FROM, only who it went to. A reply from anyone else for a guest (a forward, a line for
     * another guest) says nothing.
     */
    private fun heard(e: OrganisedEventNode, guests: List<Guest>, r: SeenReply): Heard? {
        if (r.reply.uid != e.uid || r.reply.sequence < e.sequence) return null
        val from = r.from?.let(Invites::normal) ?: return null
        val line = r.reply.attendees.firstOrNull { Invites.normal(it.party.email) == from } ?: return null
        fun guest(email: String) = guests.indexOfFirst { Invites.normal(it.email) == Invites.normal(email) }.takeIf { it >= 0 }
        /** The first address of a DELEGATED-TO or DELEGATED-FROM, with the name the reply gives it, if any. */
        fun named(param: String?): Party? {
            val email = param?.split(',')?.firstNotNullOfOrNull { Invitation.address(it.trim().trim('"')) } ?: return null
            return r.reply.attendees.firstOrNull { Invites.normal(it.party.email) == Invites.normal(email) }?.party ?: Party(email, null)
        }
        val own = guest(from)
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
                Said.ANSWER -> if ((g.at != null && g.at > r.at) || (g.answer == h.answer!!.json && g.message == m.id)) g else g.copy(answer = h.answer.json, at = r.at, message = m.id)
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
            Said.ANSWER -> ReplyJson(g.email, name ?: g.name, h.answer!!.json)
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
        const val MAX_SUMMARY = 500
        const val MAX_TEXT = 2000
        const val MAX_NOTE = 20_000
        const val MAX_GUESTS = 100
        /** The calendar parts read for replies at a time ([countReplies]), and at most when a banner asks ([current]). */
        const val BATCH = 50
        private const val SEEN_KEPT = 4000
        /** Replies are looked for from a little before the send: a server's clock can be behind this computer's. */
        private const val CLOCKS = 10 * 60_000L
    }
}
