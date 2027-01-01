/*
 * New invitation (#238): a window in Compose's style for a meeting: what, when (a day and its times, or all day), where
 * (a place or a meeting link), the guests (suggested from contacts, as To is), a note, and the account it goes from.
 * GNOME Calendar can't send invitations, so Mail does: Send puts it in the Outbox, where it waits for Undo and goes
 * once, as any message; the service writes the mail and its calendar part (an iTIP REQUEST) from what is set here. As
 * in Compose, Return in a field never sends (#233): Send is its button, Message › Send and its key (#234). A guest that
 * isn't an address is said beside Guests before Send closes the window, by Compose's own rule (addresses.ts, #245); so
 * are guests that are only the From account's own addresses, and more than the service sends an invitation to (#262).
 * Repeat (#242) says how it repeats from its first day, and Ends when it stops; the words are repeat.ts's.
 * Change… on one sent from Mail opens the same window, filled in as it is now: Send then goes as its next version (#241).
 * For one date of a repeating one (#567) it says which, and leaves out what is the whole event's: All day and Repeat. Its Guests are that date's (#619).
 * For one and all after it (#618) it says so too, with everything: they are a new invitation.
 */
import { useEffect, useId, useRef, useState } from 'react'
import { formatShortcut } from '@liberation-data/desk'
import { Button, Checkbox, PopUpButton, TextField, useCommand, useDesk, useWindowId, useWindowNote, useWindowRoute } from '@liberation-data/desk/react'
import { AddressField } from './addressField'
import type { AddressFieldHandle } from './addressField'
import { notAddressWords, readField, sameAddress } from './addresses'
import { accountName, accountNamed, accountShown, addressOf, canSendFrom, useAccounts } from './accounts'
import type { AccountJson } from './accounts'
import { Icon } from './icons'
import { outbox, takenBack } from './outbox'
import { changeKey, changing, sameWords, whenOf, zoneSaid } from './invites'
import type { OwnDate } from './invites'
import { fieldShown } from './people'
import { dayFrom, dayWords, everyFrom, MAX_TIMES, repeatChoices, untilFrom } from './repeat'
import type { RepeatEvery } from './repeat'
import { playSound } from './sounds'
import { ownAddresses } from './data'
import { SOURCE } from './source'
import type { NewEvent } from './source'
import { Commands, SEND_KEY, sendKeyNamed } from './ui'

/** The route a New Invitation window opens with; one taken back from the Outbox opens with `outbox:<sendId>`. */
export const INVITE_ROUTE = 'invite'
/** The route of a window that changes an invitation sent from Mail (#241): `invite:change:<key>` (invites.ts changeKey). */
const CHANGE_ROUTE = `${INVITE_ROUTE}:change:`
export const changeRoute = (key: string) => `${CHANGE_ROUTE}${key}`
export const inviteRoute = (route: string | undefined): boolean => route === INVITE_ROUTE || Boolean(route?.startsWith(CHANGE_ROUTE))
/** What the window at [route] changes, an event or one date of it (its changeKey), one taken back from the Outbox too; null for a new invitation. */
export const changedBy = (route: string): string | null => {
  const from = route.startsWith('outbox:') ? takenBack.get(route.slice(7))?.route : route
  return from?.startsWith(CHANGE_ROUTE) ? from.slice(CHANGE_ROUTE.length) : null
}
/** Beside Send while the accounts aren't known yet, as Mail starts. */
const WAITING = 'Getting your accounts…'
/** Over the fields of one date of a repeating event (#567). */
export const oneDateWords = (day: string): string => `Only ${dayWords(dayFrom(day)!)} changes. The other dates stay as they are.`
/** Over the fields of a date of a repeating event and all after it (#618). */
export const fromDateWords = (day: string): string => `${dayWords(dayFrom(day)!)} and all dates after it change. Guests get two messages: one that the event ends before then, and a new invitation, which they answer again.`
/** The same, once a try of it may have gone, one of the two messages or both. */
export const fromDateAgainWords = (day: string): string => `${dayWords(dayFrom(day)!)} and all dates after it change. Send sends guests what hasn’t gone yet.`
/** Beside Send, once all of an event is given another time or repeat: its [n] dates changed on their own (#567) go by the new one, if they are still dates of it. */
export const notKeptWords = (n: number): string => (n === 1 ? '1 date you changed or cancelled on its own won’t be kept.' : `${n} dates you changed or cancelled on their own won’t be kept.`)
/** Beside Send, of the [n] dates changed on their own that stay so (#625); [more]: after [notKeptWords]. */
export const keptWords = (n: number, more = false): string =>
  n === 0 ? '' : more ? ` ${n} more ${n === 1 ? 'stays as it is.' : 'stay as they are.'}` : n === 1 ? '1 date you changed or cancelled on its own stays as it is.' : `${n} dates you changed or cancelled on their own stay as they are.`
/** After it: [names], the first few of them, invited only to [n] of those [of] dates (#619). */
export const aloneWords = (names: readonly string[], n: number, of: number): string => {
  const said = names.length > 4 ? [...names.slice(0, 3), `${names.length - 3} more`] : names
  const who = said.length > 1 ? `${said.slice(0, -1).join(', ')} and ${said.at(-1)}` : said[0]
  return ` ${who}, invited only to ${of === 1 ? 'that date' : n === 1 ? 'one of them' : 'some of them'}, will get a cancellation.`
}
export const NOTHING_CHANGED = 'Nothing has changed, so there is nothing to send.'

/** The fields as they are set. Dates are `2026-12-22`, times `08:00`, as the browser's date and time fields give them. */
export interface InviteForm {
  readonly summary: string
  readonly allDay: boolean
  readonly date: string
  readonly start: string
  readonly end: string
  /** All day: the last day. */
  readonly lastDay: string
  readonly location: string
  readonly guests: string
  readonly note: string
  /** How it repeats (#242), and what ends that: `until`, its last day, or after `times` in all, as typed. */
  readonly repeat: RepeatEvery | 'never'
  readonly ends: 'never' | 'until' | 'times'
  readonly until: string
  readonly times: string
}

/** One that doesn't repeat: what Repeat and Ends start from. */
const ONCE = { repeat: 'never', ends: 'never', until: '', times: '10' } as const

const pad = (n: number) => String(n).padStart(2, '0')
const dateText = (d: Date) => `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
const timeText = (d: Date) => `${pad(d.getHours())}:${pad(d.getMinutes())}`

/** A new meeting starts at the next whole hour, for an hour; one that wouldn't end by midnight (from 10 pm), at 9 the next morning. */
export function startingForm(now: Date = new Date()): InviteForm {
  let start = new Date(now)
  start.setMinutes(0, 0, 0)
  start.setHours(start.getHours() + 1)
  if (start.getDate() !== now.getDate() || start.getHours() >= 23) start = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1, 9)
  const end = new Date(start.getTime() + 3_600_000)
  return { summary: '', allDay: false, date: dateText(start), start: timeText(start), end: timeText(end), lastDay: dateText(start), location: '', guests: '', note: '', ...ONCE }
}

/**
 * The most guests the service sends an invitation to (Organised.MAX_GUESTS): kept to it by the table both tests read,
 * service/src/test/resources/invite-cases.json (InviteCasesTest.kt, newInvite.dom.test.tsx), as its words are.
 */
export const MAX_GUESTS = 100
export const NO_GUESTS = 'Add someone to invite.'
export const tooManyWords = (guests: number): string => `Mail sends an invitation to ${MAX_GUESTS} guests at most. Take out ${guests - MAX_GUESTS}.`

/** Who an invitation goes to, as the service plans it (Organised.plan): Guests' addresses, [own] (the From account's) left out. */
export function invitedOf(guests: string, own: readonly string[]): readonly string[] {
  const mine = new Set(own.map(sameAddress))
  return readField(guests).emails.filter(e => !mine.has(sameAddress(e)))
}

/** Minutes since midnight of a `08:30`; null for anything else. */
const minutes = (t: string): number | null => {
  const m = /^(\d{2}):(\d{2})$/.exec(t)
  return m ? Number(m[1]) * 60 + Number(m[2]) : null
}
const asTime = (n: number) => `${pad(Math.floor(n / 60))}:${pad(n % 60)}`

/** A new start, the meeting keeping its length; an end that would pass midnight stops at 23:59. */
export function moveStart(form: InviteForm, start: string): InviteForm {
  const was = minutes(form.start)
  const end = minutes(form.end)
  const now = minutes(start)
  if (was === null || end === null || now === null || end <= was) return { ...form, start }
  return { ...form, start, end: asTime(Math.min(now + (end - was), 23 * 60 + 59)) }
}

/**
 * What stops it going, by field, in words beside the field: nothing to call it, a guest that isn't an address (read by
 * the service's rule, as Compose's To is), no guests (nothing typed, commas alone, or only [own], the From account's
 * addresses, #262), more guests than the service sends to, an end not after its start, no day; and, repeating (#242), no
 * day it stops, one before it starts, or a number of times the service doesn't take.
 */
export function formProblems(f: InviteForm, own: readonly string[] = []): { readonly summary?: string; readonly date?: string; readonly start?: string; readonly end?: string; readonly lastDay?: string; readonly guests?: string; readonly until?: string; readonly times?: string } {
  const out: Record<string, string> = {}
  if (!f.summary.trim()) out.summary = 'Add what the meeting is.'
  const guests = readField(f.guests)
  if (guests.bad.length) out.guests = notAddressWords(guests.bad)
  else {
    const invited = invitedOf(f.guests, own).length
    if (!invited) out.guests = NO_GUESTS
    else if (invited > MAX_GUESTS) out.guests = tooManyWords(invited)
  }
  if (!/^\d{4}-\d{2}-\d{2}$/.test(f.date)) out.date = 'Choose the day.'
  if (f.repeat !== 'never') {
    if (f.ends === 'until') {
      if (!dayFrom(f.until)) out.until = 'Choose the day it stops.'
      else if (f.until < f.date) out.until = 'It stops before it starts. Choose a later day.'
    }
    if (f.ends === 'times' && !(/^\d+$/.test(f.times.trim()) && Number(f.times) >= 2 && Number(f.times) <= MAX_TIMES)) out.times = `Choose a number from 2 to ${MAX_TIMES}.`
  }
  if (f.allDay) {
    if (f.lastDay && /^\d{4}-\d{2}-\d{2}$/.test(f.lastDay) && f.lastDay < f.date) out.lastDay = 'The last day is before the first. Choose a later one.'
  } else {
    const s = minutes(f.start)
    const e = minutes(f.end)
    if (s === null) out.start = 'Choose when it starts.'
    if (e === null) out.end = 'Choose when it ends.'
    else if (s !== null && e <= s) out.end = 'It ends before it starts. Choose a later time.'
  }
  return out
}

/**
 * This computer's zone by its name. The app gives a computer set to a bare offset one at its start (electron/zone.cjs,
 * #589). Without that, `TZ=GMT+10` is `+10:00` here, the sign the wrong way round: `UTC-10:00`, then; and `TZ=AEST-10`
 * has no name, and the service's is right. Never by this page's own clock, which Chromium then runs at +10:00 for the
 * first, and at UTC for the second (#585).
 */
export function ownZone(): string | undefined {
  const name: string | undefined = Intl.DateTimeFormat().resolvedOptions().timeZone
  if (!name || name === 'Etc/Unknown') return undefined
  return /^[+-]/.test(name) ? `UTC${name.startsWith('+') ? '-' : '+'}${name.slice(1)}` : name
}

/** The meeting as the service takes it ([NewEvent]), in [zone], the person's own. */
export function eventOf(f: InviteForm, zone: string | undefined = ownZone()): NewEvent {
  const first = dayFrom(f.date)
  return {
    summary: f.summary.trim(),
    date: f.date,
    ...(f.allDay ? { allDay: true, ...(f.lastDay && f.lastDay !== f.date ? { endDate: f.lastDay } : {}) } : { start: f.start, end: f.end }),
    ...(zone ? { zone } : {}),
    ...(f.location.trim() ? { location: f.location.trim() } : {}),
    ...(f.note.trim() ? { note: f.note.trim() } : {}),
    ...(f.repeat !== 'never'
      ? { repeat: { every: first ? everyFrom(f.repeat, first) : f.repeat, ...(f.ends === 'until' ? { until: f.until } : f.ends === 'times' ? { times: Number(f.times) } : {}) } }
      : {}),
  }
}

/** The form an invitation taken back from the Outbox was sent with. */
export function formOf(event: NewEvent, guests: string): InviteForm {
  return {
    summary: event.summary,
    allDay: event.allDay === true,
    date: event.date,
    start: event.start ?? '09:00',
    end: event.end ?? '10:00',
    lastDay: event.endDate ?? event.date,
    location: event.location ?? '',
    guests,
    note: event.note ?? '',
    repeat: event.repeat?.every ?? ONCE.repeat,
    ends: event.repeat?.until ? 'until' : event.repeat?.times ? 'times' : 'never',
    until: event.repeat?.until ?? ONCE.until,
    times: event.repeat?.times ? String(event.repeat.times) : ONCE.times,
  }
}

/** Whether two say the same meeting to the same guests: then there is nothing to send, or nothing was changed. */
const sameMeeting = (a: NewEvent, aGuests: string, b: NewEvent, bGuests: string): boolean => {
  return sameWords(a, b) && samePeople(aGuests, bGuests)
}
const samePeople = (a: string, b: string): boolean => {
  const people = (guests: string) => JSON.stringify(readField(guests).emails.map(sameAddress).sort())
  return people(a) === people(b)
}

export function NewInvitation() {
  const [route] = useWindowRoute()
  const id = useWindowId()
  const desk = useDesk()
  // Undo Send, or Edit on one not sent: as it was, with its send id, so it still goes once.
  const [restored] = useState(() => (route.startsWith('outbox:') ? takenBack.get(route.slice(7)) : undefined))
  // One sent already, being changed (#241): as it is now, its times in its own zone, from the account that sent it.
  const [change] = useState(() => {
    const key = changedBy(route)
    return key === null ? undefined : (restored?.changes ?? changing.get(key))
  })
  // One date alone; with all after it, it is a meeting of its own, everything of it set here.
  const day = change?.version.after ? undefined : change?.version.date
  const [form, setForm] = useState<InviteForm>(() => (restored?.message.event ? formOf(restored.message.event, restored.message.to) : change ? formOf(change.event, change.guests) : startingForm()))
  const set = <K extends keyof InviteForm>(key: K, value: InviteForm[K]) => setForm(f => ({ ...f, [key]: value }))
  const accounts = useAccounts()
  const senders = SOURCE === 'service' ? (accounts?.accounts.filter(canSendFrom) ?? []) : []
  const [from, setFrom] = useState<string | null>(() => restored?.message.account ?? change?.account ?? null)
  const fromNow = from ?? (senders[0] ? accountName(senders[0]) : null)
  // As in Compose: with its account signed out of, another is the person's to choose, though only one is left (#840).
  const chooses = useRef(false)
  if (fromNow && senders.length && !accountNamed(fromNow, accounts?.accounts)) chooses.current = true
  // Until the accounts are known, neither is whose addresses aren't guests: Send waits for them (#275).
  const waiting = SOURCE === 'service' && !accounts
  // Who isn't a guest (#262): the From account's own address and its aliases, as the service leaves out; with no account to go from
  // (the made-up mail), the addresses Mail calls "me".
  const own = fromNow ? [addressOf(fromNow), ...(accountNamed(fromNow, accounts?.accounts)?.aliases ?? [])] : [...ownAddresses()]
  // One date's guests left as they are go as they are, one the account's own address by now among them.
  const problemsOf = (f: InviteForm) => formProblems(f, day && change && samePeople(f.guests, change.guests) ? [] : own)
  const [shown, setShown] = useState<ReturnType<typeof formProblems>>({})
  // Errors are said once Send is pressed, and lifted as each is put right (HIG §6, Text input).
  const [pressed, setPressed] = useState(false)
  /*
   * The guests that weren't addresses as Send was last pressed, and how many times it has been (#245): as in Compose,
   * what is said beside Guests names only those still there, so an entry being typed isn't called wrong mid-word, and
   * the keyboard goes to the end of the first, so the list of people comes for it again.
   */
  const [notAddresses, setNotAddresses] = useState<{ readonly bad: readonly string[]; readonly told: number }>({ bad: [], told: 0 })
  useEffect(() => {
    if (!pressed) return
    const { guests, ...rest } = problemsOf(form)
    const bad = readField(form.guests).bad
    const still = notAddresses.bad.filter(entry => bad.includes(entry))
    // Lifted for good, as Compose's: one changed, then typed back, isn't said again until Send is pressed.
    if (still.length < notAddresses.bad.length) setNotAddresses(was => ({ ...was, bad: still }))
    setShown(still.length ? { ...rest, guests: notAddressWords(still) } : bad.length ? rest : { ...rest, ...(guests ? { guests } : {}) })
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [form, pressed, notAddresses.bad, own.join()])
  const guestsField = useRef<AddressFieldHandle>(null)
  const [said, setSaid] = useState('')
  // Send pressed on a change that changes nothing (#241): said, until something is.
  const [unchanged, setUnchanged] = useState(false)
  useEffect(() => setUnchanged(false), [form])
  useEffect(() => {
    const field = guestsField.current
    const entry = notAddresses.bad[0]
    if (!notAddresses.told || !field || entry === undefined) return
    // The keyboard there already (Send's key pressed in the field): no focus to read the field's words with, so said.
    setSaid(field.hasFocus() ? notAddressWords(notAddresses.bad) : '')
    // On its token, which says what is wrong with it (#671); one not a token yet, at the end of the text.
    field.focusEntry(entry)
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [notAddresses.told])
  /*
   * Guests all addresses but no one to invite (only the From account's own) or too many (#262): as for one that isn't
   * an address, the keyboard goes to the end of Guests, and what is wrong is read out if it is there already.
   */
  const [guestsTold, setGuestsTold] = useState<{ readonly words: string; readonly told: number }>({ words: '', told: 0 })
  useEffect(() => {
    const field = guestsField.current
    if (!guestsTold.told || !field) return
    setSaid(field.hasFocus() ? guestsTold.words : '')
    field.focus()
  }, [guestsTold])
  useWindowNote(form.summary.trim() || undefined)
  const sendId = useRef(restored?.message.sendId ?? crypto.randomUUID())
  const fromLabel = (a: AccountJson) => {
    const address = accountShown(a, accounts?.accounts)
    return a.name ? `${a.name} <${a.email}>${address.slice(a.email.length)}` : address
  }
  const what = useRef<HTMLInputElement>(null)
  const noteId = useId()
  useEffect(() => what.current?.focus(), [])

  const close = () => {
    if (id) desk.close(id)
  }
  // The window came back without what it was changing, or what was taken back into it (the page started again): never a
  // new invitation in its place.
  const lost = (route.startsWith('outbox:') && !restored) || (changedBy(route) !== null && !change)
  // eslint-disable-next-line react-hooks/exhaustive-deps
  useEffect(() => void (lost && close()), [lost])

  // Closed, by any way there is, what was taken back is let go; Mail stopping, or its page dying, closes no window (#512).
  useEffect(
    () => () => {
      if (!restored || (id && desk.getState().stack.includes(id))) return
      takenBack.delete(restored.message.sendId)
      outbox.letGo(restored.message.sendId)
    },
    // eslint-disable-next-line react-hooks/exhaustive-deps
    [],
  )

  // A try that may have gone went from this account: from another, what is sent now couldn't be a later version of it (#241).
  const fromFixed = Boolean(restored?.maybe)
  // Its times are in the zone they were set in: one kept since before Mail stopped may be edited in another (#512).
  const zone = change?.event.zone ?? restored?.message.event?.zone
  const elsewhere = zone && !form.allDay && zone !== ownZone() ? `Times are in ${zoneSaid(zone)}.` : null

  const first = dayFrom(form.date)
  // One kept in the Outbox by an older Mail (#512) says only how many there are.
  const changedAlone: readonly OwnDate[] = typeof change?.own === 'number' ? Array.from({ length: change.own }, () => ({ day: '', nth: 0, alone: [] })) : (change?.own ?? [])
  // Those of its dates changed on their own that it won't have (#567): all, by another time or repeat; of a date and all after it, by another end alone only those past it (Organised.split).
  const now = eventOf(form, zone)
  const endless = (e: NewEvent) => whenOf(change?.version.after && e.repeat ? { ...e, repeat: { every: e.repeat.every } } : e)
  const { until, times } = now.repeat ?? {}
  const one = Boolean(until && change?.next && until < change.next)
  const dropped = one || endless(now) !== endless(change?.event ?? now) ? changedAlone : change?.version.after ? changedAlone.filter(d => (until ? d.day > until : times ? d.nth > times : false)) : []
  // Those typed in Guests get the whole instead.
  const typed = new Set(readField(form.guests).emails.map(sameAddress))
  const alone = new Map(dropped.flatMap(d => d.alone).map(g => [sameAddress(g.email), g.name ?? g.email] as const).filter(([e]) => !typed.has(e)))
  const notKept = dropped.length ? notKeptWords(dropped.length) + (alone.size ? aloneWords([...alone.values()], dropped.filter(d => d.alone.some(g => alone.has(sameAddress(g.email)))).length, dropped.length) : '') : ''
  // Of a date and all after it kept by an older Mail, without `next`, which stay isn't known.
  const ownWords = notKept + (change?.version.after && !change.next ? '' : keptWords(changedAlone.length - dropped.length, dropped.length > 0))
  const send = () => {
    if (waiting) return
    setPressed(true)
    const problems = problemsOf(form)
    setShown(problems)
    const { emails, bad } = readField(form.guests)
    if (bad.length) setNotAddresses(was => ({ bad, told: was.told + 1 }))
    else if (problems.guests && emails.length) setGuestsTold(was => ({ words: problems.guests!, told: was.told + 1 }))
    if (Object.keys(problems).length) return
    const event = eventOf(form, zone)
    // Once a try of it may have gone, it is sent all the same: the guests may have what that said.
    if (change && !fromFixed && !change.unsure && sameMeeting(event, form.guests, change.event, change.guests)) return setUnchanged(true)
    playSound('sent')
    takenBack.delete(sendId.current)
    outbox.add({
      message: {
        to: form.guests,
        subject: `${change && !change.version.after ? 'Updated invitation' : 'Invitation'}: ${event.summary}`,
        text: '',
        html: '',
        sendId: sendId.current,
        event,
        ...(change ? { change: change.version } : {}),
        ...(fromNow ? { account: fromNow } : {}),
      },
      route: change ? changeRoute(changeKey(change.version)) : INVITE_ROUTE,
      toShown: fieldShown(form.guests),
      ...(change ? { changes: change } : {}),
      tries: restored?.tries ?? 0,
      ...(restored?.maybe ? { maybe: true } : {}),
    })
    close()
  }

  // Message › Send and its key (#234), as in Compose: what pressing Send does.
  // It reads Guests: an address half typed there is made a token first, as typed (#671).
  useCommand(Commands.send, send, { endsEditing: true })

  return (
    <form
      className="compose new-invite"
      onSubmit={e => {
        e.preventDefault()
        send()
      }}
      // Return in a field never sends (#233): Send is the form's button, and the browser would press it.
      onKeyDown={e => {
        if (e.key === 'Enter' && e.target instanceof HTMLInputElement && !e.nativeEvent.isComposing && e.keyCode !== 229) e.preventDefault()
      }}
    >
      <div className="compose-fields invite-fields">
        {day && <p className="invite-one-date">{oneDateWords(day)}</p>}
        {change?.version.after && <p className="invite-one-date">{(fromFixed ? fromDateAgainWords : fromDateWords)(change.version.date!)}</p>}
        {!change && !fromFixed && (senders.length > 1 || chooses.current) && fromNow && (
          <PopUpButton label="From" value={fromNow} onChange={setFrom} options={senders.map(a => ({ value: accountName(a), label: fromLabel(a) }))} />
        )}
        <TextField ref={what} label="What" value={form.summary} onChange={e => set('summary', e.target.value)} placeholder="Planning" error={shown.summary} />
        <div className="invite-times">
          <div className="invite-when-fields">
            <TextField label={form.allDay ? 'First day' : 'Date'} type="date" value={form.date} onChange={e => setForm(f => ({ ...f, date: e.target.value, lastDay: f.lastDay < e.target.value ? e.target.value : f.lastDay }))} error={shown.date} />
            {form.allDay ? (
              <TextField label="Last day" type="date" value={form.lastDay} min={form.date} onChange={e => set('lastDay', e.target.value)} error={shown.lastDay} />
            ) : (
              <>
                <TextField label="Start" type="time" value={form.start} onChange={e => setForm(f => moveStart(f, e.target.value))} error={shown.start} />
                <TextField label="End" type="time" value={form.end} onChange={e => set('end', e.target.value)} error={shown.end} />
              </>
            )}
          </div>
          {elsewhere && <p className="invite-zone">{elsewhere}</p>}
        </div>
        {!day && <Checkbox label="All day" checked={form.allDay} onChange={on => set('allDay', on)} />}
        {!day && <div className="invite-repeat">
          <PopUpButton
            label="Repeat"
            value={form.repeat === 'never' || !first ? form.repeat : everyFrom(form.repeat, first)}
            onChange={v => set('repeat', v)}
            options={[{ value: 'never', label: 'Doesn’t repeat' }, ...repeatChoices(first)]}
          />
          {form.repeat !== 'never' && (
            <div className="invite-when-fields">
              <PopUpButton
                label="Ends"
                value={form.ends}
                onChange={ends => setForm(f => ({ ...f, ends, until: ends === 'until' && first && f.until < f.date ? untilFrom(first) : f.until }))}
                options={[
                  { value: 'never', label: 'Never' },
                  { value: 'until', label: 'On a day' },
                  { value: 'times', label: 'After a number of times' },
                ]}
              />
              {form.ends === 'until' && <TextField label="Until" type="date" value={form.until} min={form.date} onChange={e => set('until', e.target.value)} error={shown.until} />}
              {form.ends === 'times' && <TextField label="Times in all" type="number" min={2} max={MAX_TIMES} value={form.times} onChange={e => set('times', e.target.value)} error={shown.times} />}
            </div>
          )}
        </div>}
        <TextField label="Where" value={form.location} onChange={e => set('location', e.target.value)} placeholder="A place, or a meeting link" />
        <AddressField ref={guestsField} label="Guests" value={form.guests} onChange={v => set('guests', v)} placeholder="name@example.com" error={shown.guests} />
        <div className="desk-field invite-note">
          <label htmlFor={noteId} className="desk-label">Note</label>
          <textarea id={noteId} className="desk-input" rows={4} value={form.note} onChange={e => set('note', e.target.value)} />
        </div>
      </div>
      <div className="compose-foot">
        <span className="visually-hidden" role="status">{said}</span>
        <span className="invite-unchanged" role="status">{waiting ? WAITING : unchanged ? NOTHING_CHANGED : ownWords}</span>
        <span className="grow" />
        <Button onClick={close}>Cancel</Button>
        {/* As Compose's: no default button, Return doesn't press it (#230, HIG §6); its key said where it is pressed. */}
        <Button type="submit" icon={<Icon name="sent" />} title={`Send (${formatShortcut(SEND_KEY)})`} aria-keyshortcuts={sendKeyNamed()} disabled={waiting}>Send</Button>
      </div>
    </form>
  )
}
