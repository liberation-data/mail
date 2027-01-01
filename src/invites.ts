/*
 * Meeting invitations (#227). The service reads a message's calendar part (a text/calendar, or an invite.ics), and
 * says what the event is and this person's part in it (GET /api/invites/<message>); the reader shows that over the
 * message (inviteBanner.tsx). Accept, Maybe and Decline go through the Outbox as any message does: it waits for Undo,
 * goes once however often it is tried, and the service writes the reply (iTIP's REPLY, by mail) from the invitation,
 * so the page names only the message and the answer. Made-up mail carries its invitation on the message (data.ts).
 */
import { useEffect, useState, useSyncExternalStore } from 'react'
import type { Attachment, Message } from './data'
import { outbox } from './outbox'
import type { Outbox, OutboxEvent, Queued } from './outbox'
import { sameAddress } from './addresses'
import { dayFrom, dayWords, repeatWords } from './repeat'
import type { Repeat } from './repeat'
import { addressText, suggested } from './people'
import { nameOfId } from './accounts'
import { setAnswersTold, SOURCE } from './source'
import type { EventVersion, NewEvent } from './source'

export type InviteAnswer = 'accepted' | 'tentative' | 'declined'

export interface InviteParty {
  readonly email: string
  readonly name: string | null
}

/** A guest of an event sent from Mail (#238), and their answer as their own replies say; null for none yet. */
export interface GuestAnswer extends InviteParty {
  readonly answer: InviteAnswer | null
  /** Who they passed the invitation on to, if they did (#244): that one's answer isn't counted. */
  readonly passedTo?: InviteParty | null
  /** What they said of single dates of a repeating event (#242): `date` an ISO instant, or a day for an all-day one. */
  readonly dates?: readonly { readonly date: string; readonly answer: InviteAnswer }[]
  /** Mail read the letters of their address wrongly (#599): nothing is sent to it, so a cancellation leaves them out. */
  readonly misread?: boolean
}

/**
 * A reply to an event sent from Mail: who answered, and what. A guest passing it on: `passedTo`, no answer. Someone
 * answering for a guest who passed it to them: their own address and answer, `answeredFor` the guest; not counted (#244).
 * `date`: the one date of a repeating event it is about (#242), as [GuestAnswer.dates]; none, all of it.
 * `dates`: what the same reply answers of other single dates (#576).
 */
export interface ReplyAnswer extends InviteParty {
  readonly answer: InviteAnswer | null
  readonly passedTo?: InviteParty | null
  readonly answeredFor?: InviteParty | null
  readonly date?: string | null
  readonly dates?: GuestAnswer['dates']
}

/** An invitation as the service reads it. Times are ISO instants, or dates for an all-day event (`end` the day after). */
export interface Invite {
  /** `reply`: a guest's answer to an event sent from Mail (#238), with `reply` saying who and what. */
  readonly method: 'request' | 'cancel' | 'reply'
  readonly cancelled: boolean
  readonly summary: string | null
  readonly allDay: boolean
  readonly start: string
  readonly end: string
  /** The wall times as the invitation wrote them, in its own zone; none for UTC or a date. */
  readonly startLocal: string | null
  readonly endLocal: string | null
  /** The event's zone: an IANA name, or the name the invitation gives (Outlook's "W. Europe Standard Time"). */
  readonly zone: string | null
  readonly location: string | null
  readonly link: string | null
  readonly organizer: InviteParty | null
  readonly recurring: boolean
  readonly guests: number
  /** This account's place on the guest list; null when it isn't on it. */
  readonly me: InviteParty | null
  /** This person's answer: as Mail sent it, else as the invitation says; null for none yet. */
  readonly answer: InviteAnswer | null
  readonly answeredAt: string | null
  /** Accept, Maybe and Decline can be offered; when not, `why` says so in words (a cancellation needs none). */
  readonly answerable: boolean
  readonly why: string | null
  /** The event (by account, UID and RECURRENCE-ID): every copy of an invitation to it says the same. */
  readonly event: string
  /** Sent from Mail (#238): the event as the service keeps it, for Add to calendar; null or absent for any other. */
  readonly organised?: string | null
  /** Its guests, in the order invited, and their answers. */
  readonly guestAnswers?: readonly GuestAnswer[] | null
  /** On a reply to it: who answered, and what. */
  readonly reply?: ReplyAnswer | null
  /**
   * This person's answer, yes or maybe, went from Mail and its event was for their calendar app (#289): on an
   * invitation, the answer it shows; on a cancellation, the one before it. Never where the account's provider keeps
   * its own calendar copy (Google's, Outlook's).
   */
  readonly handedOver?: boolean
  /** Sent from Mail and still on: the SEQUENCE it has, and the meeting as New invitation sets it, to change or cancel it (#241). */
  readonly sequence?: number | null
  readonly planned?: NewEvent | null
  /** A later version of it may have gone (#301): its guests may have that one. */
  readonly unsure?: boolean
  /** How one sent from Mail repeats (#242), on its copy in Sent; null for any other. */
  readonly repeat?: Repeat | null
  /** Of a repeating one sent from Mail: its dates to come, and every one changed or cancelled on its own (#567). */
  readonly dates?: readonly SeriesDate[] | null
  /** On the copy of one date's own change: the day of the series it is about. */
  readonly day?: string | null
  /** Changed from a date on (#618): that day, on the invitation that goes on from an earlier one, and on the one that ends before it. */
  readonly goesOnFrom?: string | null
  readonly goesOnIn?: string | null
  /** The day it ends before, when the new invitation from then on, which its guests were told of, hasn't gone. */
  readonly goesOnUnsent?: string | null
  /** On the copy of one date's own change: the guests of the whole event, which that date's may not be (#619). */
  readonly seriesGuests?: readonly InviteParty[] | null
}

/** A date of a repeating event sent from Mail (#567): its `day` in the series, when it is now, and `event`, as it was changed on its own, or `cancelled`. */
export interface SeriesDate {
  readonly day: string
  readonly date: string
  readonly start: string
  readonly end: string
  readonly event?: NewEvent | null
  readonly cancelled?: boolean
  /** Of a series that ends after a number of times: how many are left from this one on, itself counted (#618). */
  readonly times?: number
  /** None before it is still on: from it on is all of them (#618). */
  readonly first?: boolean
  /** The last there is. */
  readonly last?: boolean
  /** Who is invited to it, when that isn't just the series' guests (#619). */
  readonly guests?: readonly InviteParty[]
}

/** The three answers, as the buttons, the subject and the banner say them. */
export const ANSWERS: readonly { readonly answer: InviteAnswer; readonly label: string; readonly subject: string; readonly said: string }[] = [
  { answer: 'accepted', label: 'Accept', subject: 'Accepted', said: 'You accepted' },
  { answer: 'tentative', label: 'Maybe', subject: 'Maybe', said: 'You said maybe' },
  { answer: 'declined', label: 'Decline', subject: 'Declined', said: 'You declined' },
]
export const answerOf = (a: InviteAnswer) => ANSWERS.find(x => x.answer === a)!

/** A file that may hold an invitation: a calendar part or an .ics. */
export const calendarFile = (a: Attachment): boolean => {
  const type = (a.mimeType ?? '').split(';')[0]!.trim().toLowerCase()
  return type === 'text/calendar' || type === 'application/ics' || type === 'application/x-ics' || a.name.toLowerCase().endsWith('.ics')
}

const asked = new Map<string, Promise<Invite | null>>()
/** The event each message asked about is for, so an answer that goes asks again for every copy of it. */
const eventOf = new Map<string, string>()
/** The event organised here each Sent copy asked about is, so a guest's answer counted asks again for it (#244). */
const organisedOf = new Map<string, string>()
/** The invitation each message last had from the service: what a banner asked again keeps when the service fails, not none. */
const lastOf = new Map<string, Invite>()

/** The invitation on message [id], from the service; null for none (or none Mail can read), or the one it had when asked again fails. Asked once, until [forgetInvite]. */
export function loadInvite(id: string, fetcher: typeof fetch = fetch): Promise<Invite | null> {
  let p = asked.get(id)
  if (!p) {
    p = fetcher(`/api/invites/${encodeURIComponent(id)}`)
      .then(async res => (res.ok ? (((await res.json()) as { invite?: Invite | null }).invite ?? null) : (lastOf.get(id) ?? null)))
      .then(invite => {
        if (invite) lastOf.set(id, invite)
        else lastOf.delete(id)
        if (invite) eventOf.set(id, invite.event)
        if (invite?.organised) organisedOf.set(id, invite.organised)
        return invite
      })
      .catch(() => {
        asked.delete(id)
        return lastOf.get(id) ?? null
      })
    asked.set(id, p)
  }
  return p
}
export const forgetInvite = (id: string) => void asked.delete(id)

/** Answers that went in this run, by message: made-up mail has no service to keep them. */
const sentHere = new Map<string, { readonly answer: InviteAnswer; readonly at: string }>()
/** Events cancelled in this run: as [sentHere], for made-up mail. */
const cancelledHere = new Set<string>()
const listeners = new Set<() => void>()
let version = 0
const changed = () => {
  version++
  listeners.forEach(l => l())
}
const subscribe = (l: () => void) => {
  listeners.add(l)
  return () => void listeners.delete(l)
}

/**
 * Told as an answer goes: kept for the banner, and the service's own view asked for again. So it is when a change or a
 * cancellation wasn't sent: it may have gone, which the next Change… goes by (`unsure`, #301).
 */
export function watchAnswers(box: Outbox = outbox) {
  return box.watch(({ kind, item }) => {
    const invite = item.message.invite
    const version = item.message.change ?? item.message.cancel
    if (kind === 'failed' && version) return answersCounted([version.event])
    if (kind !== 'sent') return
    if (version) {
      if (item.message.cancel && !version.date) cancelledHere.add(version.event)
      // Every copy of the event asks again: what it is now, or that it was cancelled (#241). An older one, or the
      // cancellation of those taken off, says no `organised`: known by the event it shares with one that does.
      const same = new Set([...organisedOf].filter(([, event]) => event === version.event).map(([id]) => eventOf.get(id)))
      for (const [id, event] of eventOf) if (same.has(event)) forgetInvite(id)
      answersCounted([version.event])
      changed()
    }
    if (!invite) return
    sentHere.set(invite.message, { answer: invite.answer, at: new Date().toISOString() })
    forgetInvite(invite.message)
    // Every copy of the event shows the answer now kept for it.
    for (const [id, event] of eventOf) if (event === item.event) forgetInvite(id)
    changed()
  })
}
watchAnswers()

/**
 * Guests' answers counted by the service as they came (#244), or a later version that may have gone (#314), for [events] (null: any, as after the stream dropped):
 * the Sent copies of those asked for again, so a banner shown learns of it without being opened again.
 */
export function answersCounted(events: readonly string[] | null) {
  let any = false
  for (const [id, event] of organisedOf) if (!events || events.includes(event)) {
    forgetInvite(id)
    any = true
  }
  if (any) changed()
}
setAnswersTold(answersCounted)

/** The invitation on [m] as the banner shows it, the answers sent in this run over it; null for none, or while asked. */
export function useInvite(m: Message): Invite | null {
  const v = useSyncExternalStore(subscribe, () => version)
  const ask = SOURCE === 'service' && !m.invite && (m.attachments ?? []).some(calendarFile)
  const [loaded, setLoaded] = useState<Invite | null>(null)
  useEffect(() => {
    if (!ask) return
    let live = true
    void loadInvite(m.id).then(i => live && setLoaded(i))
    return () => {
      live = false
    }
  }, [ask, m.id, v])
  const invite = m.invite ?? (ask ? loaded : null)
  const here = sentHere.get(m.id)
  if (invite?.organised && SOURCE !== 'service' && cancelledHere.has(invite.organised)) return { ...invite, cancelled: true }
  return invite && here && SOURCE !== 'service' ? { ...invite, answer: here.answer, answeredAt: here.at } : invite
}

/** This message's answer in the Outbox, or one for its [event] from another copy, if one is waiting, going, held or not sent. */
export const pendingAnswer = (items: readonly Queued[], message: string, event?: string): Queued | undefined =>
  items.find(i => i.message.invite?.message === message) ?? (event ? items.find(i => i.message.invite && i.event === event) : undefined)

/** "Accepted: Planning", as the service writes it. */
export const replySubject = (invite: Invite, answer: InviteAnswer) => `${answerOf(answer).subject}: ${invite.summary ?? '(no title)'}`

/** The organiser as the Outbox shows them. */
export const organiserShown = (invite: Invite) => invite.organizer?.name ?? invite.organizer?.email ?? 'the organiser'

let sendCount = 0
const newSendId = () => globalThis.crypto?.randomUUID?.() ?? `${Date.now().toString(36)}-${(sendCount++).toString(36)}-${Math.random().toString(36).slice(2, 10)}`

/** A press of Accept, Maybe or Decline: the answer goes into the Outbox, a send of its own, and waits there for Undo. */
export function answerInvite(m: Message, invite: Invite, answer: InviteAnswer, box: Outbox = outbox, sendId: string = newSendId()) {
  if (!invite.answerable || pendingAnswer(box.items, m.id, invite.event)) return
  box.add({
    message: { to: invite.organizer?.email ?? '', subject: replySubject(invite, answer), text: '', html: '', sendId, invite: { message: m.id, answer } },
    route: '',
    toShown: organiserShown(invite),
    event: invite.event,
  })
}

// ---- when, in words -------------------------------------------------------------------------------------------------

/** "Tue 22 Dec", as the reader's dates are written. */
const dayOf = (d: Date, timeZone?: string) => {
  const p = Object.fromEntries(new Intl.DateTimeFormat('en-AU', { weekday: 'short', day: 'numeric', month: 'short', timeZone }).formatToParts(d).map(x => [x.type, x.value]))
  return `${p.weekday} ${p.day} ${p.month}`
}
const TIME: Intl.DateTimeFormatOptions = { hour: 'numeric', minute: '2-digit' }
const dateOf = (iso: string) => new Date(`${iso.slice(0, 10)}T12:00:00Z`)
const wallOf = (local: string) => new Date(`${local.slice(0, 16)}:00Z`)
/** A wall time as `2026-12-22T08:00`, of [d] in [timeZone] (the reader's own when none). */
const wallIn = (d: Date, timeZone?: string) => {
  const p = Object.fromEntries(
    new Intl.DateTimeFormat('en-CA', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' })
      .formatToParts(d)
      .map(x => [x.type, x.value]),
  )
  return `${p.year}-${p.month}-${p.day}T${p.hour}:${p.minute}`
}

/** Start and end on one line: "Tue 22 Dec, 8:00 am – 9:00 am", or each with its day when they differ. */
function span(start: Date, end: Date, timeZone: string | undefined) {
  const day = (d: Date) => dayOf(d, timeZone)
  const time = (d: Date) => d.toLocaleTimeString('en-AU', { ...TIME, timeZone })
  if (day(start) === day(end)) return `${day(start)}, ${time(start)} – ${time(end)}`
  return `${day(start)}, ${time(start)} – ${day(end)}, ${time(end)}`
}

/** A zone's name, for a person: `Etc/GMT+10`, ten hours behind UTC for all its sign says, is "UTC-10:00" (#589). */
export const zoneSaid = (zone: string) =>
  zone.replace(/^Etc\/GMT([+-])([1-9]\d?)$/, (_, sign, hours) => `UTC${sign === '+' ? '-' : '+'}${hours.padStart(2, '0')}:00`).replace(/_/g, ' ')

/**
 * When, in the reader's own zone ([timeZone], for tests), and in the event's when its clock says otherwise ("8:00 pm –
 * 9:00 pm W. Europe Standard Time"). An all-day event is its days, the same everywhere.
 */
export function inviteWhen(invite: Pick<Invite, 'allDay' | 'start' | 'end' | 'startLocal' | 'endLocal' | 'zone'>, timeZone?: string): { readonly here: string; readonly there: string | null } {
  if (invite.allDay) {
    const start = dateOf(invite.start)
    const last = new Date(dateOf(invite.end).getTime() - 86_400_000)
    const day = (d: Date) => dayOf(d, 'UTC')
    return { here: last <= start ? `${day(start)}, all day` : `${day(start)} – ${day(last)}, all day`, there: null }
  }
  const start = new Date(invite.start)
  const end = new Date(invite.end)
  const here = span(start, end, timeZone)
  if (!invite.startLocal || wallIn(start, timeZone) === invite.startLocal.slice(0, 16)) return { here, there: null }
  const there = span(wallOf(invite.startLocal), wallOf(invite.endLocal ?? invite.startLocal), 'UTC')
  return { here, there: invite.zone ? `${there} ${zoneSaid(invite.zone)}` : there }
}

/** How an event sent from Mail repeats (#242), in words: "Every week on Tuesday, until Tue 23 Mar 2027". Null when it doesn't, or isn't Mail's. */
export function inviteRepeats(invite: Invite): string | null {
  const first = dayFrom((invite.startLocal ?? invite.start).slice(0, 10))
  return invite.repeat && first ? repeatWords(invite.repeat, first) : null
}

// ---- invitations sent from Mail (#238) --------------------------------------------------------------------------------

/** "accepted", "said maybe", "declined": a guest's answer, as a reply's banner says it. */
export const answeredWords: Record<InviteAnswer, string> = { accepted: 'accepted', tentative: 'said maybe', declined: 'declined' }

const named = (p: InviteParty) => p.name ?? p.email

/**
 * "Sushila Rao accepted: Planning, Tue 22 Dec 8:00", in the reader's zone ([timeZone], for tests); "Bo passed it on to
 * Kai: …" and "Kai accepted for Bo: …" when it was passed on (#244); "Bo declined one date: Planning, Tue 5 Jan 2027 8:00"
 * for a single date of a repeating event (#242).
 */
export function replyWords(invite: Invite, timeZone?: string): string {
  const reply = invite.reply
  const who = reply ? named(reply) : 'A guest'
  const what = invite.summary ?? '(no title)'
  const at = reply?.date ?? invite.start
  const allDay = at.length === 10
  const start = allDay ? dateOf(at) : new Date(at)
  const zone = allDay ? 'UTC' : timeZone
  const part = (type: string) => new Intl.DateTimeFormat('en-AU', { hour: 'numeric', minute: '2-digit', hourCycle: 'h23', timeZone: zone }).formatToParts(start).find(p => p.type === type)?.value ?? ''
  const day = reply?.date ? dateWords(at, zone) : dayOf(start, zone)
  const when = allDay ? day : `${day} ${Number(part('hour'))}:${part('minute')}`
  const said = reply?.passedTo ? `passed it on to ${named(reply.passedTo)}` : `${reply?.answer ? answeredWords[reply.answer] : 'answered'}${reply?.answeredFor ? ` for ${named(reply.answeredFor)}` : ''}${reply?.date ? (reply.answer === 'tentative' ? ' to one date' : ' one date') : ''}`
  return `${who} ${said}: ${what}, ${when}`
}

/** Beside a reply passed on (#244): that Mail counts only a guest's own answer. Null for any other reply. */
export function replyNote(invite: Invite): string | null {
  const reply = invite.reply
  if (reply?.passedTo) return `Mail counts only a guest’s own answer, so an answer from ${named(reply.passedTo)} won’t be counted.`
  if (reply?.answeredFor) return `${named(reply)} isn’t on the guest list, so this answer isn’t counted: Mail counts only a guest’s own.`
  return null
}

/** A guest's answer in words, beside their name: "Accepted", "No answer yet", and who they passed it on to (#244). */
export function guestSays(g: GuestAnswer): string {
  const said = g.answer ? answerOf(g.answer).subject : 'No answer yet'
  return g.passedTo ? `${said} · passed on to ${named(g.passedTo)}` : said
}

/** The day of one date of a repeating event, "Tue 5 Jan 2027", in the reader's zone ([timeZone], for tests). */
const dateWords = (date: string, timeZone?: string) => dayWords(dayFrom(date.length === 10 ? date : wallIn(new Date(date), timeZone).slice(0, 10))!)

/** What a guest, or one reply of theirs, said of single dates of a repeating event (#242): "Tue 5 Jan 2027: declined, Tue 12 Jan 2027: said maybe". Null for none. */
export const datesSaid = (g: GuestAnswer | ReplyAnswer, timeZone?: string): string | null =>
  g.dates?.length ? g.dates.map(d => `${dateWords(d.date, timeZone)}: ${answeredWords[d.answer]}`).join(', ') : null

/** "2 accepted, 1 declined, 1 hasn’t answered": the guests' answers in a line, for the banner's summary. */
export function answersLine(guests: readonly GuestAnswer[]): string {
  const count = (a: InviteAnswer | null) => guests.filter(g => g.answer === a).length
  const parts = [
    [count('accepted'), 'accepted'],
    [count('tentative'), 'said maybe'],
    [count('declined'), 'declined'],
  ].filter(([n]) => Number(n) > 0).map(([n, w]) => `${n} ${w}`)
  const none = count(null)
  if (none) parts.push(none === 1 ? '1 hasn’t answered' : `${none} haven’t answered`)
  return parts.join(', ')
}

// ---- changing and cancelling one sent from Mail (#241) -----------------------------------------------------------------

/** What a Change window starts from: the version it changes, the meeting and its guests as they are, and its account. */
export interface ChangeStart {
  readonly version: EventVersion
  readonly event: NewEvent
  readonly guests: string
  readonly account: string | undefined
  /** Its guests may have a later version (#301), so it is sent even if nothing here is changed. */
  readonly unsure: boolean
  /** All of a repeating one, or a date and all after it (#618): those of its dates changed or cancelled on their own (#567), which another time undoes. A number: how many, in one an older Mail kept (#512). */
  readonly own?: readonly OwnDate[] | number
  /** A date and all after it (#618): the day of the one after it, where the service lists one; ended before that, it is one date alone, as the window shows it (#625). */
  readonly next?: string | undefined
}
/** One of those: its day in the series, which one of the dates changed it is (the first is 1), and those invited to it and not the whole (#619): not kept, it is cancelled for them. */
export interface OwnDate {
  readonly day: string
  readonly nth: number
  readonly alone: readonly InviteParty[]
}
/** What a Change window is known by: its event, and the day when it is for one date alone (#567), `+` after it with all after it (#618). */
export const changeKey = ({ event, date, after }: EventVersion): string => (date ? `${date}${after ? '+' : ''}/${event}` : event)
/** By [changeKey], for the window opened to change it (`invite:change:<key>`). */
export const changing = new Map<string, ChangeStart>()

let openChange: (key: string) => void = () => {}
/** How the app opens the window that changes an invitation, given once at start (app.tsx). */
export const setChangeOpener = (open: (key: string) => void) => {
  openChange = open
}

/** Whether [invite], a copy in Sent, can be changed or cancelled: the newest of an event sent from Mail, still on. */
export const changeable = (invite: Invite): boolean => Boolean(invite.organised && invite.planned && typeof invite.sequence === 'number' && !invite.cancelled)

/** Who is invited to all of [invite], on the copy of one date's change too (#619). */
const seriesGuests = (invite: Invite): readonly InviteParty[] => invite.seriesGuests ?? invite.guestAnswers ?? []
/** Who is invited to its date on [day] (#619). */
const dayGuests = (invite: Invite, day: string): readonly InviteParty[] => invite.dates?.find(d => d.day === day)?.guests ?? seriesGuests(invite)

const guestsText = (guests: readonly InviteParty[]) => guests.map(g => addressText(suggested(g.name, g.email))).join(', ')

/** The dates of [invite] that can be changed or cancelled on their own (#567): none for a single meeting. */
export const datesOf = (invite: Invite): readonly SeriesDate[] => (changeable(invite) ? (invite.dates ?? []).filter(d => !d.cancelled) : [])

/** "Tue 5 Jan 2027", and when that date is now if it was moved. */
export function dateSaid(invite: Invite, d: SeriesDate, timeZone?: string): string {
  const day = dayWords(dayFrom(d.day)!)
  if (d.cancelled) return `${day}: cancelled`
  if (!d.event) return day
  // Only its guests are others (#619).
  if (d.guests && invite.planned && sameWords(dateEvent(invite.planned, d.day), d.event)) return `${day}: other guests`
  return invite.planned && whenOf(dateEvent(invite.planned, d.day)) === whenOf(d.event) ? `${day}: changed` : `${day}: now ${inviteWhen({ allDay: d.start.length === 10, start: d.start, end: d.end, startLocal: null, endLocal: null, zone: null }, timeZone).here}`
}

/** Whether two say the same meeting, its guests aside. */
export const sameWords = (a: NewEvent, b: NewEvent): boolean => {
  const words = (e: NewEvent) => JSON.stringify([whenOf(e), e.summary, e.location ?? '', e.note ?? ''])
  return words(a) === words(b)
}

/** When [e] is and how it repeats, to compare. */
export const whenOf = (e: NewEvent): string =>
  JSON.stringify([e.date, e.start?.slice(0, 5), e.end?.slice(0, 5), e.endDate && e.endDate !== e.date ? e.endDate : null, Boolean(e.allDay), e.repeat ? [e.repeat.every, e.repeat.until ?? null, e.repeat.times ?? null] : null])

/** What was changed or cancelled on its own, for the banner of the whole event; empty for none. */
export const ownDates = (invite: Invite): readonly string[] => (invite.day ? [] : (invite.dates ?? []).filter(d => d.event || d.cancelled).map(d => dateSaid(invite, d)))

/** The date of [series] on [day], as a meeting of its own. */
export function dateEvent(series: NewEvent, day: string): NewEvent {
  const { repeat: _, endDate, ...rest } = series
  if (!endDate) return { ...rest, date: day }
  const at = (d: string) => Date.parse(`${d}T00:00:00Z`)
  return { ...rest, date: day, endDate: new Date(at(day) + at(endDate) - at(series.date)).toISOString().slice(0, 10) }
}

/** [invite]'s series from [day] on, as a series of its own (#618): with those left, when it ends after a number of times. The last alone is that date as it is now. */
function restOf(invite: Invite, day: string): NewEvent {
  const { repeat } = invite.planned!
  const date = invite.dates?.find(d => d.day === day)
  const left = repeat?.times ? date?.times : undefined
  const rest = dateEvent(invite.planned!, day)
  // The last of them alone doesn't repeat.
  return !repeat || left === 1 || repeat.until === day || date?.last ? (date?.event ?? rest) : { ...rest, repeat: left ? { ...repeat, times: left } : repeat }
}

/** What the banner says of an event changed from a date on (#618): on the invitation that goes on, and on the one that ends; none for any other. */
export function splitWords(invite: Invite): readonly string[] {
  const day = (d: string) => dayWords(dayFrom(d)!)
  return [
    ...(invite.goesOnFrom ? [`Goes on from an earlier invitation, which ends before ${day(invite.goesOnFrom)}.`] : []),
    ...(invite.goesOnIn ? [`From ${day(invite.goesOnIn)}, it goes on in another invitation.`] : []),
    ...(invite.goesOnUnsent ? [`It ends before ${day(invite.goesOnUnsent)}. Guests were told that a new invitation follows, and as far as Mail knows it hasn’t gone. If it isn’t in the Outbox or in Sent, send one with New invitation.`] : []),
  ]
}

/** Change…: the invitation's own window, filled in as it is now; for the one date of it on [day] (#567), [after] with all after it (#618), or all of it. */
export function changeInvite(invite: Invite, day?: string, after = false) {
  if (!changeable(invite)) return
  // From the first still on is all of it.
  if (after && invite.dates?.find(d => d.day === day)?.first) return changeInvite(invite)
  const version = { event: invite.organised!, sequence: invite.sequence!, ...(day ? { date: day } : {}), ...(day && after ? { after } : {}) }
  const series = seriesGuests(invite)
  const own = (invite.dates ?? []).filter(d => !day || d.day >= day).flatMap((d, i): OwnDate[] => (d.event || d.cancelled ? [{ day: d.day, nth: i + 1, alone: (d.guests ?? []).filter(g => !series.some(s => sameAddress(s.email) === sameAddress(g.email))) }] : []))
  const event = day && after ? restOf(invite, day) : day ? (invite.dates?.find(d => d.day === day)?.event ?? dateEvent(invite.planned!, day)) : invite.planned!
  // Of one date alone, or a series cut to its last, those invited to that date (#619).
  const guests = day && !event.repeat ? dayGuests(invite, day) : series
  changing.set(changeKey(version), { version, event, guests: guestsText(guests), account: nameOfId(version.event.slice(0, version.event.lastIndexOf(':o:'))), unsure: Boolean(invite.unsure), ...((!day || after) && event.repeat && own.length ? { own, ...(after ? { next: invite.dates?.find(d => d.day > day!)?.day } : {}) } : {}) })
  openChange(changeKey(version))
}

/** Whom a cancellation of [invite] can't be sent to (#599), and whether that is everyone. */
export function notTold(invite: Invite): { readonly guests: readonly GuestAnswer[]; readonly all: boolean } {
  const guests = (invite.guestAnswers ?? []).filter(g => g.misread)
  return { guests, all: guests.length > 0 && guests.length === invite.guestAnswers!.length }
}

/** What Cancel event says of them, before anything is sent; null for none. [after]: cancelling or changing ([what]) a date and all after it (#617, #618), which is sent to every guest. */
export function notToldWords(invite: Invite, after = false, what: 'cancel' | 'change' = 'cancel'): string | null {
  const { guests, all } = notTold(invite)
  if (!guests.length) return null
  const [these, it] = guests.length === 1 ? ['this address', 'it'] : ['these addresses', 'them']
  const who = guests.map(g => (g.name ? `${g.name} (${g.email})` : g.email)).join(', ')
  if (after) return `Mail read the letters of ${these} wrongly, so nothing can be sent to ${it}: ${who}. To ${what} from a date on, choose Change guests, type ${it} again and send that first.`
  return `${who} won’t be told. Mail read the letters of ${these} wrongly, so nothing can be sent to ${it}. ${all ? 'There is no one else to tell, so' : 'To tell them too,'} choose Change guests, type ${it} again and send that first.`
}

/** Cancel event: its cancellation, or that of the one date of it on [day] (#567), and with [after] all after it (#617), goes into the Outbox, a send of its own, and waits there for Undo. */
export function cancelEvent(invite: Invite, day?: string, after = false, box: Outbox = outbox, sendId: string = newSendId()) {
  if (!changeable(invite) || pendingChange(box.items, invite.organised!)) return
  const misread = new Set((invite.guestAnswers ?? []).filter(g => g.misread).map(g => g.email))
  const guests = (day && !after ? dayGuests(invite, day) : seriesGuests(invite)).filter(g => !misread.has(g.email))
  box.add({
    message: { to: guestsText(guests), subject: `Cancelled: ${invite.summary ?? '(no title)'}`, text: '', html: '', sendId, cancel: { event: invite.organised!, sequence: invite.sequence!, ...(day ? { date: day } : {}), ...(day && after ? { after } : {}) }, ...(invite.organizer ? { account: invite.organizer.email } : {}) },
    route: '',
    toShown: guests.map(named).join(', '),
  })
}

/** The change or cancellation of [event] in the Outbox, if one is waiting, going, held or not sent. */
export const pendingChange = (items: readonly Queued[], event: string): Queued | undefined =>
  items.find(i => (i.message.change ?? i.message.cancel)?.event === event)

/** What the banner says of it. */
export function changeWords(pending: Queued | undefined): string | null {
  if (!pending) return null
  const what = pending.message.cancel ? 'cancellation' : 'change'
  switch (pending.state.k) {
    case 'waiting':
    case 'sending':
      return `Sending your ${what}`
    case 'held':
      return `Your ${what} waits in the Outbox`
    case 'failed':
      return `Your ${what} ${pending.state.uncertain ? 'may have been sent' : 'wasn’t sent'}. See the Outbox.`
  }
}

type CalendarNative = { mailNative?: { addToCalendar?: (event: string) => Promise<{ ok?: boolean; error?: string } | null> } }
const calendarNative = () => (globalThis as CalendarNative).mailNative?.addToCalendar

/** Whether Add to calendar can be offered: in the desktop app, which hands the event to the system's calendar app. Not in a browser tab. */
export const canAddToCalendar = (): boolean => typeof calendarNative() === 'function'

/** What Add to calendar does, in words, beside its button. */
export const ADD_TO_CALENDAR_HELP = 'Opens it in your calendar app to add it.'

/**
 * Add to calendar: the desktop app opens the event's own copy (METHOD:PUBLISH, the same UID) with the system's calendar
 * app, which shows it and offers to add it; nothing is added without the person. For an event sent from Mail (#238) by
 * its organised id, for one answered yes or maybe (#289) by its event. Null when it was handed over, else why not, in
 * words.
 */
export async function addToCalendar(event: string): Promise<string | null> {
  const add = calendarNative()
  if (!add) return 'Add to calendar works in the Mail app, not in a browser tab.'
  const done = await add(event).catch(() => null)
  return done?.ok ? null : (done?.error ?? 'Mail couldn’t hand the event to your calendar app.')
}

// ---- invitations answered (#289) --------------------------------------------------------------------------------------

/**
 * An answer, yes or maybe, that has gone (not at the press: after Undo, once sent): the desktop app hands its event to
 * the calendar app, as Add to calendar does, and the calendar app asks before adding it. The service names the event
 * (`answered`) only where its copy is wanted: never for Decline, nor where the account's provider has put the
 * invitation in a calendar of its own (Google's, Outlook's), which would make it twice. Null when nothing is handed
 * over (a browser tab, [can] false); else what [addToCalendar] says: null when handed over, else why not.
 */
export function handOverAnswer(e: OutboxEvent, can: boolean = canAddToCalendar()): Promise<string | null> | null {
  if (e.kind !== 'sent' || !e.answered || !e.item.message.invite || !can) return null
  return addToCalendar(e.answered)
}

/** What is said when the answer went and its event couldn't go to the calendar app: the banner's Add to calendar tries again. */
export const handOverFailedWords = (why: string) => `Your answer was sent. ${why}`

/** On a cancellation of an event handed to the calendar app: Mail can't take it out of there. */
export const CANCELLED_IN_CALENDAR = 'If you added it to your calendar, remove it there.'
