// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { act, cleanup, createEvent, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { setLookChoice, ToastProvider } from '@liberation-data/desk/react'
import { App, desk } from './app'
import cases from '../service/src/test/resources/invite-cases.json'
import { aloneWords, eventOf, formProblems, invitedOf, MAX_GUESTS, moveStart, NO_GUESTS, ownZone, startingForm, tooManyWords } from './newInvite'
import { setOwnAddresses, THREADS } from './data'
import type { Message } from './data'
import { drafts } from './drafts'
import { changeInvite, changing } from './invites'
import type { Invite } from './invites'
import { InviteBanner, MessageInvite } from './inviteBanner'
import { outbox, reopen, takenBack } from './outbox'
import type { Queued } from './outbox'
import { OutboxToasts } from './outboxView'
import { addressInput, addressValue, replaceAddresses, removeToken, tokenNamed } from './addressTesting'

/* New invitation (#238): the window's states, Return that never sends, Send into the Outbox once, Undo back into it. */

const open = () => {
  act(() => {
    const id = desk.openInstance('invite', { route: 'invite' })
    desk.setRoute(id, 'invite')
  })
  return () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
}
const field = (form: HTMLElement, label: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? addressInput(form, label) : within(form).getByLabelText<HTMLInputElement>(label))
const type = (form: HTMLElement, label: string, value: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? replaceAddresses(field(form, label), value) : fireEvent.change(field(form, label), { target: { value } }))
const press = (form: HTMLElement, name: string) => fireEvent.click(within(form).getByRole('button', { name }))
/** Return in a field, as a browser has it: left alone, it presses the form's submit button (which happy-dom doesn't do). */
const pressReturn = (input: HTMLInputElement) => {
  input.focus()
  const e = createEvent.keyDown(input, { key: 'Enter' })
  fireEvent(input, e)
  const button = input.form && [...input.form.elements].find((b): b is HTMLButtonElement => (b as HTMLButtonElement).type === 'submit')
  if (!e.defaultPrevented && button) fireEvent.click(button)
}
const fill = (form: HTMLElement) => {
  type(form, 'What', 'Planning')
  type(form, 'Date', '2026-12-22')
  type(form, 'Start', '08:00')
  type(form, 'End', '09:00')
  type(form, 'Where', 'Room 4')
  type(form, 'Guests', 'Sushila Rao <sushila.rao@example.com>, bo@example.net')
}

describe('the meeting as it is set', () => {
  it('starts at the next whole hour for an hour; late at night, at 9 the next morning', () => {
    expect(startingForm(new Date(2026, 11, 21, 14, 20))).toMatchObject({ date: '2026-12-21', start: '15:00', end: '16:00', allDay: false })
    expect(startingForm(new Date(2026, 11, 21, 23, 30))).toMatchObject({ date: '2026-12-22', start: '09:00', end: '10:00' })
    // The month's last night: the next month's first morning, not a month on.
    expect(startingForm(new Date(2026, 11, 31, 23, 30))).toMatchObject({ date: '2027-01-01', start: '09:00', end: '10:00' })
    expect(startingForm(new Date(2026, 10, 30, 23, 5))).toMatchObject({ date: '2026-12-01', start: '09:00' })
    // An hour from 11 pm would end at midnight, before its start on the clock: the next morning instead.
    expect(startingForm(new Date(2026, 11, 21, 22, 30))).toMatchObject({ date: '2026-12-22', start: '09:00', end: '10:00' })
    expect(formProblems({ ...startingForm(new Date(2026, 11, 21, 22, 30)), summary: 'x', guests: 'bo@example.net' })).toEqual({})
  })
  it('a new start keeps its length; an end that would pass midnight stops before it', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), start: '08:00', end: '09:30' }
    expect(moveStart(f, '10:00')).toMatchObject({ start: '10:00', end: '11:30' })
    expect(moveStart(f, '23:00')).toMatchObject({ end: '23:59' })
  })
  it('says what stops it beside each field', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), summary: '' }
    expect(formProblems(f)).toEqual({ summary: 'Add what the meeting is.', guests: 'Add someone to invite.' })
    expect(formProblems({ ...f, summary: 'x', guests: 'bo@example.net', end: '07:00', start: '08:00' })).toEqual({ end: 'It ends before it starts. Choose a later time.' })
    expect(formProblems({ ...f, summary: 'x', guests: 'bo@example.net', allDay: true, date: '2026-12-22', lastDay: '2026-12-21' })).toEqual({ lastDay: 'The last day is before the first. Choose a later one.' })
  })
  it('reads Guests by Compose’s rule: an entry that isn’t an address named, commas alone no one (#245)', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), summary: 'x' }
    expect(formProblems({ ...f, guests: 'Sushila Rao <sushila.rao@example.com>, bo' })).toEqual({ guests: '“bo” isn’t an email address. Choose someone from the list or type a whole address.' })
    expect(formProblems({ ...f, guests: 'te, bo@example' })).toEqual({ guests: '“te” and “bo@example” aren’t email addresses. Choose people from the list or type whole addresses.' })
    expect(formProblems({ ...f, guests: ' , ' })).toEqual({ guests: 'Add someone to invite.' })
    expect(formProblems({ ...f, guests: 'Sushila Rao <sushila.rao@example.com>; bo@example.net,' })).toEqual({})
  })
  it('invites whom the service would, the From account’s own left out, by the table its test reads too (#262)', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), summary: 'x' }
    expect(cases.cases.some(c => c.invited.length === 0) && cases.cases.some(c => c.invited.length > 0)).toBe(true)
    for (const c of cases.cases) {
      expect(invitedOf(c.guests, [c.from]), JSON.stringify(c)).toEqual(c.invited)
      expect(formProblems({ ...f, guests: c.guests }, [c.from]), JSON.stringify(c)).toEqual(c.invited.length ? {} : { guests: cases.noGuests })
    }
    expect(NO_GUESTS).toBe(cases.noGuests)
  })
  it('as many guests as the service sends to, and no more: one over, said how many to take out (#262)', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), summary: 'x' }
    expect(MAX_GUESTS).toBe(cases.maxGuests)
    const guests = (n: number) => Array.from({ length: n }, (_, i) => `guest${i + 1}@example.net`).join(', ')
    // The service's words, less "so nothing was sent": nothing has been yet.
    expect(cases.tooMany.startsWith(tooManyWords(101).split('.')[0]!)).toBe(true)
    expect(formProblems({ ...f, guests: guests(MAX_GUESTS) })).toEqual({})
    expect(formProblems({ ...f, guests: `ada.lovelace@example.org, ${guests(MAX_GUESTS)}` }, ['ada.lovelace@example.org'])).toEqual({})
    expect(formProblems({ ...f, guests: guests(MAX_GUESTS + 1) })).toEqual({ guests: `Mail sends an invitation to ${cases.maxGuests} guests at most. Take out 1.` })
    expect(formProblems({ ...f, guests: guests(MAX_GUESTS + 3) })).toEqual({ guests: `Mail sends an invitation to ${cases.maxGuests} guests at most. Take out 3.` })
  })
  it('goes to the service as its fields and the zone it is set in', () => {
    const f = { ...startingForm(new Date(2026, 11, 21, 7, 0)), summary: ' Planning ', date: '2026-12-22', start: '08:00', end: '09:00', location: ' Room 4 ' }
    expect(eventOf(f, 'Australia/Sydney')).toEqual({ summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', zone: 'Australia/Sydney', location: 'Room 4' })
    expect(eventOf({ ...f, allDay: true, lastDay: '2026-12-23' }, 'Australia/Sydney')).toEqual({ summary: 'Planning', date: '2026-12-22', allDay: true, endDate: '2026-12-23', zone: 'Australia/Sydney', location: 'Room 4' })
  })
})

describe('New Invitation, in its window', () => {
  beforeEach(() => void render(<App />))
  afterEach(() => {
    act(() => {
      for (const id of [...desk.getState().stack]) if (id.startsWith('invite')) desk.close(id)
    })
    cleanup()
    for (const q of [...outbox.items]) outbox.takeBack(q.message.sendId)
  })

  it('has every field labelled, What first with the keyboard, and Cancel before Send', () => {
    const form = open()()
    for (const label of ['What', 'Date', 'Start', 'End', 'All day', 'Where', 'Guests', 'Note']) expect(field(form, label)).toBeTruthy()
    expect(document.activeElement).toBe(field(form, 'What'))
    expect(within(form).getAllByRole('button').slice(-2).map(b => b.textContent)).toEqual(['Cancel', 'Send'])
    expect(within(form).getByLabelText('Repeat').textContent).toContain('Doesn’t repeat')
    // All day: its first and last day, no times.
    fireEvent.click(field(form, 'All day'))
    expect(within(form).queryByLabelText('Start')).toBeNull()
    expect(field(form, 'Last day').value).toBe(field(form, 'First day').value)
  })

  /** Chooses [option] in the pop-up button [label]. */
  const choose = async (form: HTMLElement, label: string, option: string) => {
    fireEvent.click(within(form).getByLabelText(label))
    fireEvent.click(await screen.findByRole('option', { name: option }))
  }

  it('Repeat (#242): said from the day chosen, ending on a day or after some times, and sent with the meeting', async () => {
    const form = open()
    fill(form())
    expect(within(form()).queryByLabelText('Ends')).toBeNull()
    await choose(form(), 'Repeat', 'Every month on the fourth Tuesday')
    // Another day: the same choice, in that day's words; the month's fifth Tuesday is its last.
    type(form(), 'Date', '2026-12-29')
    expect(within(form()).getByLabelText('Repeat').textContent).toContain('Every month on the last Tuesday')
    await choose(form(), 'Ends', 'On a day')
    expect(field(form(), 'Until').value).toBe('2027-03-29')
    type(form(), 'Until', '2026-12-01')
    press(form(), 'Send')
    expect(within(form()).getByText('It stops before it starts. Choose a later day.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    // Chosen again, the day offered is never one before the meeting.
    await choose(form(), 'Ends', 'Never')
    await choose(form(), 'Ends', 'On a day')
    expect(field(form(), 'Until').value).toBe('2027-03-29')
    await choose(form(), 'Ends', 'After a number of times')
    type(form(), 'Times in all', '1')
    expect(within(form()).getByText('Choose a number from 2 to 999.')).toBeTruthy()
    type(form(), 'Times in all', '6')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const { sendId, event } = outbox.items[0]!.message
    expect(event!.repeat).toEqual({ every: 'monthlyLast', times: 6 })
    // Undone: as it was set.
    act(() => void reopen(sendId))
    await waitFor(() => expect(document.querySelectorAll('form.new-invite')).toHaveLength(1))
    expect(field(form(), 'Times in all').value).toBe('6')
    await choose(form(), 'Repeat', 'Doesn’t repeat')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.event).not.toHaveProperty('repeat')
  })

  it('Change… on a repeating one (#242): as it repeats now; the same is nothing to send, another end is', async () => {
    const weekly = { ...sentInvite, planned: { ...sentInvite.planned!, repeat: { every: 'weekly', until: '2027-06-29' } } } as Invite
    act(() => changeInvite(weekly))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    expect(within(form()).getByLabelText('Repeat').textContent).toContain('Every week on Tuesday')
    expect(field(form(), 'Until').value).toBe('2027-06-29')
    press(form(), 'Send')
    expect(await within(form()).findByText('Nothing has changed, so there is nothing to send.')).toBeTruthy()
    type(form(), 'Until', '2027-03-30')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.event!.repeat).toEqual({ every: 'weekly', until: '2027-03-30' })
  })

  it('one date of a repeating one (#567): asked which, only what is that date’s in the window, and sent for it alone', async () => {
    const day = (d: string, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, ...more })
    const weekly = {
      ...sentInvite, method: 'request', summary: 'Planning', start: '2099-12-22T08:00:00Z', end: '2099-12-22T09:00:00Z', recurring: true, guests: 3,
      planned: { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly' } },
      dates: [day('2020-01-07', { event: { ...sentInvite.planned!, date: '2020-01-08' } }), day('2099-12-22'), day('2099-12-29'), day('2100-01-05', { cancelled: true })],
    } as unknown as Invite
    const m = { id: 'm-weekly' } as Message
    const show = (invite: Invite) => render(<ToastProvider><InviteBanner m={m} invite={invite} items={[]} /></ToastProvider>)
    const sheet = () => screen.getByRole('dialog', { name: /which dates/ })
    let shown = show(weekly)
    fireEvent.click(shown.getByRole('button', { name: 'Change…' }))
    expect(within(sheet()).getByRole<HTMLInputElement>('radio', { name: /All dates/ }).checked).toBe(true)
    fireEvent.click(within(sheet()).getByRole('radio', { name: 'One date' }))
    // The next to come, not the one gone by.
    expect(within(sheet()).getByLabelText('Date').textContent).toContain('Tue 22 Dec 2099')
    await choose(sheet(), 'Date', 'Tue 29 Dec 2099')
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Change…' }))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    await waitFor(() => expect(form()).toBeTruthy())
    expect(within(form()).getByText('Only Tue 29 Dec 2099 changes. The other dates stay as they are.')).toBeTruthy()
    for (const label of ['All day', 'Repeat']) expect(within(form()).queryByLabelText(label)).toBeNull()
    expect(field(form(), 'Date').value).toBe('2099-12-29')
    type(form(), 'Start', '10:00')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const { sendId, change, event } = outbox.items[0]!.message
    expect(change).toEqual({ event: sentInvite.organised, sequence: 1, date: '2099-12-29' })
    expect(event).toMatchObject({ date: '2099-12-29', start: '10:00', end: '11:00' })
    expect(event).not.toHaveProperty('repeat')
    // Undone: that date's window again.
    act(() => void reopen(sendId))
    await waitFor(() => expect(within(form()).getByText(/^Only Tue 29 Dec 2099 changes/)).toBeTruthy())
    press(form(), 'Cancel')
    shown.unmount()

    // From the copy of one date's own change: that date, chosen already.
    shown = show({ ...weekly, day: '2020-01-07' })
    fireEvent.click(shown.getByRole('button', { name: 'Cancel event…' }))
    expect(within(sheet()).getByRole<HTMLInputElement>('radio', { name: 'One date' }).checked).toBe(true)
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Cancel this date' }))
    await waitFor(() => expect(outbox.items.at(-1)?.message.cancel).toEqual({ event: sentInvite.organised, sequence: 1, date: '2020-01-07' }))
    act(() => void outbox.takeBack(outbox.items.at(-1)!.message.sendId))
    shown.unmount()

    // One and all after it (#617).
    shown = show(weekly)
    fireEvent.click(shown.getByRole('button', { name: 'Cancel event…' }))
    fireEvent.click(within(sheet()).getByRole('radio', { name: /One date and all after it/ }))
    await choose(sheet(), 'From', 'Tue 29 Dec 2099')
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Cancel these dates' }))
    await waitFor(() => expect(outbox.items.at(-1)?.message.cancel).toEqual({ event: sentInvite.organised, sequence: 1, date: '2099-12-29', after: true }))
    act(() => void outbox.takeBack(outbox.items.at(-1)!.message.sendId))
    shown.unmount()
  })

  it('guests for one date alone (#619): that date’s in its window, the series’ in any other, and named when they aren’t kept', async () => {
    const day = (d: string, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, ...more })
    const planned = { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly' } }
    const { repeat: _, ...once } = planned
    const [first] = sentInvite.guestAnswers!
    const cy = { email: 'cy@example.net', name: 'Cy Dale' }
    const invite = {
      ...sentInvite, method: 'request', summary: 'Planning', start: '2099-12-29T08:00:00Z', end: '2099-12-29T09:00:00Z', recurring: true, planned, day: '2099-12-29', guestAnswers: [first, { ...cy, answer: null }], seriesGuests: sentInvite.guestAnswers,
      dates: [day('2099-12-22'), day('2099-12-29', { event: { ...once, date: '2099-12-29' }, guests: [first, cy] }), day('2100-01-05')],
    } as unknown as Invite
    const banner = (i: Invite) => render(<ToastProvider><InviteBanner m={{ id: 'm-alone' } as Message} invite={i} items={[]} /></ToastProvider>)
    const whole = banner({ ...invite, day: null })
    expect(whole.getByText('Tue 29 Dec 2099: other guests')).toBeTruthy()
    whole.unmount()
    const shown = banner(invite)
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    const open = async (which: RegExp) => {
      fireEvent.click(shown.getByRole('button', { name: 'Change…' }))
      const sheet = screen.getByRole('dialog', { name: /which dates/ })
      fireEvent.click(within(sheet).getByRole('radio', { name: which }))
      fireEvent.click(within(sheet).getByRole('button', { name: 'Change…' }))
      await waitFor(() => expect(form()).toBeTruthy())
    }
    const guests = () => addressValue(field(form(), 'Guests'))
    await open(/^All dates/)
    expect(guests()).toContain('bo@example.net')
    expect(guests()).not.toContain('cy@example.net')
    type(form(), 'Start', '07:00')
    expect(within(form()).getByText('1 date you changed or cancelled on its own won’t be kept. Cy Dale, invited only to that date, will get a cancellation.')).toBeTruthy()
    expect(aloneWords(['Cy', 'Di'], 1, 2)).toBe(' Cy and Di, invited only to one of them, will get a cancellation.')
    expect(aloneWords(['Cy', 'Di', 'Ed', 'Flo', 'Gus'], 2, 2)).toBe(' Cy, Di, Ed and 2 more, invited only to some of them, will get a cancellation.')
    // Invited to the whole now: told nothing of the kind.
    type(form(), 'Guests', 'bo@example.net, cy@example.net')
    expect(within(form()).getByText('1 date you changed or cancelled on its own won’t be kept.')).toBeTruthy()
    press(form(), 'Cancel')
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeNull())
    await open(/^One date$/)
    expect(guests()).toContain('cy@example.net')
    expect(guests()).not.toContain('bo@example.net')
    press(form(), 'Send')
    expect(within(form()).getByText('Nothing has changed, so there is nothing to send.')).toBeTruthy()
    type(form(), 'Guests', 'cy@example.net')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'cy@example.net', change: { date: '2099-12-29' } })
    shown.unmount()
  })

  it('a date changed on its own and all after it (#625): cut to that date alone, it isn’t kept; the last there is opens as it is now', async () => {
    const day = (d: string, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, ...more })
    const planned = { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly', until: '2100-01-15' } }
    const { repeat: _, ...once } = planned
    const own = (d: string) => ({ event: { ...once, date: d, location: 'Room 9' } })
    const invite = {
      ...sentInvite, planned, dates: [day('2099-12-22'), day('2099-12-29', own('2099-12-29')), day('2100-01-05'), day('2100-01-12', { ...own('2100-01-12'), last: true })],
    } as unknown as Invite
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    const said = () => form().querySelector('.invite-unchanged')!.textContent
    act(() => changeInvite(invite, '2099-12-29', true))
    await waitFor(() => expect(form()).toBeTruthy())
    expect(said()).toBe('2 dates you changed or cancelled on their own stay as they are.')
    type(form(), 'Until', '2100-01-05')
    expect(said()).toBe('1 date you changed or cancelled on its own won’t be kept. 1 more stays as it is.')
    type(form(), 'Until', '2100-01-04')
    expect(said()).toBe('2 dates you changed or cancelled on their own won’t be kept.')
    press(form(), 'Cancel')
    act(() => changeInvite(invite, '2100-01-12', true))
    await waitFor(() => expect(field(form(), 'Where').value).toBe('Room 9'))
    expect(said()).toBe('')
    press(form(), 'Cancel')
    // All dates.
    act(() => changeInvite(invite))
    await waitFor(() => expect(field(form(), 'Date').value).toBe('2099-12-22'))
    expect(said()).toBe('2 dates you changed or cancelled on their own stay as they are.')
    type(form(), 'Start', '10:00')
    expect(said()).toBe('2 dates you changed or cancelled on their own won’t be kept.')
    press(form(), 'Cancel')
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeNull())
  })

  it('a date and all after it, ended earlier: only the dates past the end are said not to be kept, and who was invited to them alone (#619)', async () => {
    const day = (d: string, times: number, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, times, ...more })
    const planned = { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly', times: 6 } }
    const { repeat: _, ...once } = planned
    const own = (d: string, email: string) => ({ event: { ...once, date: d }, guests: [...sentInvite.guestAnswers!, { email, name: null }] })
    const invite = {
      ...sentInvite, method: 'request', summary: 'Planning', start: '2099-12-22T08:00:00Z', end: '2099-12-22T09:00:00Z', recurring: true, planned,
      dates: [day('2099-12-22', 6), day('2099-12-29', 5), day('2100-01-05', 4, own('2100-01-05', 'cy@example.net')), day('2100-01-12', 3), day('2100-01-19', 2, own('2100-01-19', 'di@example.net')), day('2100-01-26', 1)],
    } as unknown as Invite
    act(() => changeInvite(invite, '2099-12-29', true))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    await waitFor(() => expect(form()).toBeTruthy())
    const kept = () => within(form()).queryByText(/its own|their own/)?.textContent ?? null
    const di = '1 date you changed or cancelled on its own won’t be kept. di@example.net, invited only to that date, will get a cancellation. 1 more stays as it is.'
    const both = '2 dates you changed or cancelled on their own stay as they are.'
    expect(kept()).toBe(both)
    // Tue 19 Jan is the fourth from Tue 29 Dec on.
    type(form(), 'Times in all', '4')
    expect(kept()).toBe(both)
    type(form(), 'Times in all', '3')
    expect(kept()).toBe(di)
    await choose(form(), 'Ends', 'On a day')
    type(form(), 'Until', '2100-01-19')
    expect(kept()).toBe(both)
    type(form(), 'Until', '2100-01-18')
    expect(kept()).toBe(di)
    // Down to the first date alone, it is what the window shows, changed on its own or not (#625).
    type(form(), 'Until', '2099-12-31')
    expect(kept()).toMatch(/^2 dates you changed or cancelled on their own won’t be kept/)
    type(form(), 'Until', '2100-01-18')
    type(form(), 'Start', '07:00')
    expect(kept()).toBe('2 dates you changed or cancelled on their own won’t be kept. cy@example.net and di@example.net, invited only to some of them, will get a cancellation.')
    press(form(), 'Cancel')
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeNull())
  })

  it('one date of a repeating one and all after it (#618): a window of its own, everything in it, filled in from that date', async () => {
    const day = (d: string, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, ...more })
    const series = {
      ...sentInvite, method: 'request', summary: 'Planning', start: '2099-12-22T08:00:00Z', end: '2099-12-22T09:00:00Z', sequence: 1,
      planned: { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly', times: 10 } },
      dates: [day('2099-12-22', { times: 10, cancelled: true }), day('2099-12-29', { times: 9 }), day('2100-01-05', { times: 8 }), day('2100-01-12', { times: 7, cancelled: true })],
      goesOnFrom: '2099-12-22',
    } as unknown as Invite
    const shown = render(<ToastProvider><InviteBanner m={{ id: 'm-split' } as Message} invite={series} items={[]} /></ToastProvider>)
    expect(shown.getByText('Goes on from an earlier invitation, which ends before Tue 22 Dec 2099.')).toBeTruthy()
    const sheet = () => screen.getByRole('dialog', { name: /which dates/ })
    fireEvent.click(shown.getByRole('button', { name: 'Change…' }))
    fireEvent.click(within(sheet()).getByRole('radio', { name: /all after it/ }))
    await choose(sheet(), 'From', 'Tue 5 Jan 2100')
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Change…' }))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    await waitFor(() => expect(form()).toBeTruthy())
    expect(within(form()).getByText(/^Tue 5 Jan 2100 and all dates after it change\. Guests get two messages/)).toBeTruthy()
    expect([field(form(), 'Date').value, field(form(), 'Times in all').value]).toEqual(['2100-01-05', '8'])
    expect(addressInput(form(), 'Guests')).toBeTruthy()
    // Another time: only the one cancelled from there on is counted as not kept.
    type(form(), 'Start', '10:00')
    expect(within(form()).getByText('1 date you changed or cancelled on its own won’t be kept.')).toBeTruthy()
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const { sendId, change, event, subject } = outbox.items[0]!.message
    expect(change).toEqual({ event: sentInvite.organised, sequence: 1, date: '2100-01-05', after: true })
    expect(event).toMatchObject({ date: '2100-01-05', start: '10:00', repeat: { every: 'weekly', times: 8 } })
    expect(subject).toBe('Invitation: Planning')
    act(() => void reopen(sendId))
    await waitFor(() => expect(within(form()).getByText(/^Tue 5 Jan 2100 and all dates after it change\. Guests get two messages/)).toBeTruthy())
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    // One of the two may have gone: it isn't said that guests get both. Kept by an older Mail, it says only how many dates are changed on their own (#619).
    const back = outbox.takeBack(sendId)!
    const maybe = { ...back, changes: { ...back.changes!, own: 1, next: undefined }, tries: 1, maybe: true, state: { k: 'failed', error: 'x', uncertain: true } } as const
    takenBack.set(sendId, maybe)
    act(() => {
      const id = desk.openInstance('invite', { route: `outbox:${sendId}` })
      desk.setRoute(id, `outbox:${sendId}`)
    })
    await waitFor(() => expect(within(form()).getByText('Tue 5 Jan 2100 and all dates after it change. Send sends guests what hasn’t gone yet.')).toBeTruthy())
    expect(within(form()).getByText('1 date you changed or cancelled on its own won’t be kept.')).toBeTruthy()
    // Which of them it has isn't known then: none is said to stay (#625).
    type(form(), 'Start', '08:00')
    expect(within(form()).queryByText(/on its own/)).toBeNull()
    press(form(), 'Cancel')
    shown.unmount()
    const earlier = render(<ToastProvider><InviteBanner m={{ id: 'm-earlier' } as Message} invite={{ ...series, goesOnFrom: null, goesOnIn: '2100-01-05' }} items={[]} /></ToastProvider>)
    expect(earlier.getByText('From Tue 5 Jan 2100, it goes on in another invitation.')).toBeTruthy()
    earlier.unmount()
    // Only the first of its two messages went, and the rest was given up.
    const half = render(<ToastProvider><InviteBanner m={{ id: 'm-half' } as Message} invite={{ ...series, goesOnFrom: null, goesOnUnsent: '2100-01-05' }} items={[]} /></ToastProvider>)
    expect(half.getByText(/^It ends before Tue 5 Jan 2100\. Guests were told that a new invitation follows/)).toBeTruthy()
    half.unmount()
  })

  it('a date and all after it (#618): another end keeps the dates changed on their own; the last alone is as it is now; from the first still on, it is all of it', async () => {
    const day = (d: string, more = {}) => ({ day: d, date: `${d}T08:00:00Z`, start: `${d}T08:00:00Z`, end: `${d}T09:00:00Z`, ...more })
    const planned = { ...sentInvite.planned!, date: '2099-12-22', repeat: { every: 'weekly', times: 5 } }
    const own = { ...sentInvite.planned!, date: '2100-01-20', location: 'Room 9' }
    const series = {
      ...sentInvite, planned,
      dates: [day('2099-12-22', { times: 5, cancelled: true }), day('2099-12-29', { times: 4, first: true }), day('2100-01-05', { times: 3 }), day('2100-01-12', { times: 2, cancelled: true }), day('2100-01-19', { times: 1, event: own, guests: [{ email: 'cy@example.net', name: null }] })],
    } as unknown as Invite
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    const kept = () => within(form()).queryByText(/won’t be kept/)?.textContent ?? null

    act(() => changeInvite(series, '2100-01-05', true))
    type(form(), 'Times in all', '9')
    expect(kept()).toBeNull()
    await choose(form(), 'Repeat', 'Every day')
    expect(kept()).toBe('2 dates you changed or cancelled on their own won’t be kept. cy@example.net, invited only to one of them, will get a cancellation.')
    press(form(), 'Cancel')

    act(() => changeInvite(series, '2100-01-19', true))
    // With its own guests (#619).
    expect(addressValue(field(form(), 'Guests'))).toBe('cy@example.net')
    expect([field(form(), 'Date').value, field(form(), 'Where').value]).toEqual(['2100-01-20', 'Room 9'])
    type(form(), 'Start', '10:00')
    expect(kept()).toBeNull()
    press(form(), 'Cancel')

    // The same of one that ends on a day.
    act(() => changeInvite({ ...series, planned: { ...planned, repeat: { every: 'weekly', until: '2100-01-19' } } } as unknown as Invite, '2100-01-19', true))
    expect([field(form(), 'Date').value, field(form(), 'Where').value]).toEqual(['2100-01-20', 'Room 9'])
    expect(within(form()).queryByLabelText('Until')).toBeNull()
    press(form(), 'Cancel')

    act(() => changeInvite(series, '2099-12-29', true))
    expect(within(form()).queryByText(/Guests get two messages/)).toBeNull()
    expect(field(form(), 'Date').value).toBe('2099-12-22')
    press(form(), 'Cancel')
  })

  it('a guest whose address was read wrongly (#599): Cancel event names them and says why first, with a way to correct it; the others are told', async () => {
    const wrong = { email: 'bo@exã¤mple.net', name: 'Bo Lind', answer: null, misread: true }
    const right = { email: 'sushila.rao@example.com', name: 'Sushila Rao', answer: null }
    const show = (i: object) => render(<ToastProvider><InviteBanner m={{ id: 'm1', attachments: [] } as unknown as Message} invite={{ ...sentInvite, method: 'request', summary: 'Planning', start: '2099-12-22T08:00:00Z', end: '2099-12-22T09:00:00Z', ...i } as Invite} items={outbox.items} /></ToastProvider>)
    const sheet = () => screen.getByRole('dialog')
    let shown = show({ guestAnswers: [right, wrong] })
    fireEvent.click(shown.getByRole('button', { name: 'Cancel event…' }))
    expect(outbox.items).toHaveLength(0)
    expect(within(sheet()).getByText(/^Bo Lind \(bo@exã¤mple\.net\) won’t be told\. Mail read the letters of this address wrongly/).id).toBe(sheet().getAttribute('aria-describedby'))
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Cancel event' }))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.toShown).toBe('Sushila Rao')
    expect(outbox.items[0]!.message.to).toBe('Sushila Rao <sushila.rao@example.com>')
    act(() => void outbox.takeBack(outbox.items[0]!.message.sendId))
    shown.unmount()

    // A repeating one: said over its dates too, for one of them as for all.
    const planned = { ...sentInvite.planned!, repeat: { every: 'weekly' } }
    shown = show({ planned, day: '2099-12-29', dates: [{ day: '2099-12-29', date: 'x', start: '2099-12-29T08:00:00Z', end: '2099-12-29T09:00:00Z' }], guestAnswers: [wrong, right, { ...wrong, email: 'kai@exã¤mple.net', name: null }] })
    fireEvent.click(shown.getByRole('button', { name: 'Cancel event…' }))
    expect(within(sheet()).getByText(/^Bo Lind \(bo@exã¤mple\.net\), kai@exã¤mple\.net won’t be told\. .* these addresses wrongly, .* type them again/)).toBeTruthy()
    // From a date on is a change, which every guest is sent (#617): not until they are corrected.
    fireEvent.click(within(sheet()).getByRole('radio', { name: /all after it/ }))
    expect(within(sheet()).getByText(/^Mail read the letters of these addresses wrongly, so nothing can be sent to them: Bo Lind \(bo@exã¤mple\.net\), kai@exã¤mple\.net\. To cancel from a date on, choose Change guests/)).toBeTruthy()
    expect(within(sheet()).getByRole<HTMLButtonElement>('button', { name: 'Cancel these dates' }).disabled).toBe(true)
    fireEvent.click(within(sheet()).getByRole('radio', { name: 'One date' }))
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Cancel this date' }))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'Sushila Rao <sushila.rao@example.com>', cancel: { date: '2099-12-29' } })
    act(() => void outbox.takeBack(outbox.items[0]!.message.sendId))
    // Nor changed from a date on (#618); one date's change, or all of it, says so when it is sent.
    fireEvent.click(shown.getByRole('button', { name: 'Change…' }))
    expect(within(sheet()).queryByText(/Mail read the letters/)).toBeNull()
    fireEvent.click(within(sheet()).getByRole('radio', { name: /all after it/ }))
    expect(within(sheet()).getByText(/To change from a date on, choose Change guests/)).toBeTruthy()
    expect(within(sheet()).getByRole<HTMLButtonElement>('button', { name: 'Change…' }).disabled).toBe(true)
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Cancel' }))
    shown.unmount()

    // No one else to tell: only the way to correct it.
    shown = show({ guestAnswers: [wrong] })
    fireEvent.click(shown.getByRole('button', { name: 'Cancel event…' }))
    expect(within(sheet()).getByText('No guest can be told')).toBeTruthy()
    expect(within(sheet()).getByRole<HTMLButtonElement>('button', { name: 'Cancel event' }).disabled).toBe(true)
    fireEvent.click(within(sheet()).getByRole('button', { name: 'Change guests…' }))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    await waitFor(() => expect(form()).toBeTruthy())
    expect(addressInput(form(), 'Guests')).toBeTruthy()
    press(form(), 'Cancel')
    shown.unmount()
  })

  it('all of a repeating one given another time or repeat (#567): that its own dates aren’t kept is said before Send', async () => {
    const dates = [{ day: '2027-01-05', date: 'x', start: 'x', end: 'x', event: sentInvite.planned }, { day: '2027-01-12', date: 'x', start: 'x', end: 'x', cancelled: true }]
    act(() => changeInvite({ ...sentInvite, planned: { ...sentInvite.planned!, repeat: { every: 'weekly' } }, dates } as Invite))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    const said = () => within(form()).queryByText('2 dates you changed or cancelled on their own won’t be kept.') !== null
    type(form(), 'Where', 'Room 9')
    expect(said()).toBe(false)
    type(form(), 'Start', '10:00')
    expect(said()).toBe(true)
    type(form(), 'Start', '08:00')
    expect(said()).toBe(false)
    await choose(form(), 'Repeat', 'Doesn’t repeat')
    expect(said()).toBe(true)
  })

  it('Return in a field never sends; Send does, once, into the Outbox, and the window closes', async () => {
    const form = open()
    fill(form())
    for (const label of ['What', 'Where', 'Guests', 'Start']) pressReturn(field(form(), label))
    expect(outbox.items).toHaveLength(0)
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(1)
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const [queued] = outbox.items
    expect(queued!.route).toBe('invite')
    expect(queued!.toShown).toContain('Sushila Rao')
    expect(queued!.message).toMatchObject({ to: 'Sushila Rao <sushila.rao@example.com>, bo@example.net', subject: 'Invitation: Planning', event: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', location: 'Room 4' } })
    expect(queued!.message.event!.zone).toBeTruthy()
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(0)
  })

  it('Send is Compose’s: no default button, its key said; Message › Send and Ctrl+Shift+D send it, once (#234)', async () => {
    const form = open()
    const send = within(form()).getByRole('button', { name: 'Send' })
    expect(send.getAttribute('title')).toBe('Send (Ctrl+Shift+D)')
    expect(send.getAttribute('aria-keyshortcuts')).toBe('Control+Shift+D')
    expect(send.dataset['intent']).toBe('normal')
    fill(form())
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    const item = await screen.findByRole('menuitem', { name: /^Send/ })
    expect(item.getAttribute('aria-disabled')).not.toBe('true')
    fireEvent.click(item)
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ subject: 'Invitation: Planning', event: { summary: 'Planning' } })
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(0)
    outbox.takeBack(outbox.items[0]!.message.sendId)
    const again = open()
    fill(again())
    const at = field(again(), 'Guests')
    act(() => void fireEvent.keyDown(at, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    act(() => void fireEvent.keyDown(at, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true, repeat: true }))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(0)
  })

  it('with Compose open too, Message › Send and its key send only the window in front, held or not', async () => {
    let compose = ''
    act(() => {
      compose = desk.openInstance('compose', { route: 'new' })
      desk.setRoute(compose, 'new')
    })
    const composeForm = () => document.querySelector<HTMLElement>(`[data-desk-window="${CSS.escape(compose)}"] form.compose`)!
    type(composeForm(), 'To', 'tess@example.org')
    type(composeForm(), 'Subject', 'Saturday')
    const form = open()
    fill(form())
    const at = field(form(), 'Guests')
    at.focus()
    // Held: the invitation goes, and the repeats don't press Send in Compose, in front once it has gone.
    act(() => void fireEvent.keyDown(at, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    for (let i = 0; i < 3; i++) act(() => void fireEvent.keyDown(document.activeElement ?? document.body, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true, repeat: true }))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    await act(() => new Promise(r => setTimeout(r, 20)))
    expect(outbox.items).toHaveLength(1)
    expect(outbox.items[0]!.message.subject).toBe('Invitation: Planning')
    expect(desk.getState().stack).toContain(compose)
    expect(document.querySelector('[role=dialog]')).toBeNull()
    // Another invitation behind Compose: Message › Send is Compose's, and the invitation stays.
    const second = open()
    fill(second())
    act(() => desk.focus(compose))
    fireEvent.click(screen.getByRole('menuitem', { name: 'Message' }))
    fireEvent.click(await screen.findByRole('menuitem', { name: /^Send/ }))
    await act(() => new Promise(r => setTimeout(r, 20)))
    expect(outbox.items.filter(q => q.message.event)).toHaveLength(1)
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(1)
    act(() => {
      if (desk.getState().stack.includes(compose)) desk.close(compose)
    })
    await act(() => new Promise(r => setTimeout(r, 20)))
    for (const d of [...drafts.items]) await drafts.remove(d.id)
  })

  it('taken back in another time zone, keeps the one its times were set in, and says so (#512)', async () => {
    const event = { summary: 'Planning', date: '2027-01-05', start: '09:00', end: '10:00', zone: 'Pacific/Chatham' }
    act(() => outbox.add({ message: { to: 'bo@example.net', subject: 'Invitation: Planning', text: '', html: '', sendId: 'zone-000000000001', event }, route: 'invite', toShown: 'bo' }))
    act(() => void reopen('zone-000000000001'))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    expect(within(form()).getByText('Times are in Pacific/Chatham.')).toBeTruthy()
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.event).toEqual(event)
  })

  it('taken back, then cancelled, is let go; not while its window is open (#512)', async () => {
    const letGo = vi.spyOn(outbox, 'letGo')
    try {
      const form = open()
      fill(form())
      press(form(), 'Send')
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      const sendId = outbox.items[0]!.message.sendId
      act(() => void reopen(sendId))
      await waitFor(() => expect(field(form(), 'What').value).toBe('Planning'))
      expect(letGo).not.toHaveBeenCalled()
      press(form(), 'Cancel')
      await waitFor(() => expect(letGo).toHaveBeenCalledWith(sendId))
      expect(takenBack.has(sendId)).toBe(false)
    } finally {
      letGo.mockRestore()
    }
  })

  it('Undo brings it back as it was, with the same send id, so it still goes once', async () => {
    const form = open()
    fill(form())
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const sendId = outbox.items[0]!.message.sendId
    act(() => void reopen(sendId))
    await waitFor(() => expect(document.querySelectorAll('form.new-invite')).toHaveLength(1))
    expect(field(form(), 'What').value).toBe('Planning')
    expect(addressValue(field(form(), 'Guests'))).toBe('Sushila Rao <sushila.rao@example.com>, bo@example.net')
    expect(document.querySelectorAll('form.compose:not(.new-invite)')).toHaveLength(0)
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.sendId).toBe(sendId)
  })

  const sentInvite = {
    organised: 'gmail:ada.lovelace@example.org:o:1', sequence: 1, cancelled: false,
    planned: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', zone: 'Europe/London', location: 'Room 4' },
    guestAnswers: [{ email: 'sushila.rao@example.com', name: 'Sushila Rao', answer: null }, { email: 'bo@example.net', name: null, answer: null }],
    organizer: { email: 'ada.lovelace@example.org', name: 'Ada Lovelace' },
  } as unknown as Invite

  it('Change… of one set in a zone named by its hours: said with the sign as a person reads it (#589)', () => {
    act(() => changeInvite({ ...sentInvite, planned: { ...sentInvite.planned!, zone: 'Etc/GMT+10' } }))
    expect(screen.getByText('Times are in UTC-10:00.')).toBeTruthy()
  })

  it('Change… of the made-up mail’s, whose event names no account, is from its organiser', async () => {
    act(() => changeInvite({ ...sentInvite, organised: 'roadmap-2026' }))
    const form = [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    type(form, 'Where', 'Room 5')
    press(form, 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.account).toBe('ada.lovelace@example.org')
  })

  it('Change… (#241): filled in as it is, in its own zone, one window; unchanged isn’t sent; a try that may have gone is named', async () => {
    act(() => changeInvite(sentInvite))
    act(() => changeInvite(sentInvite))
    const forms = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')]
    expect(forms()).toHaveLength(1)
    const form = () => forms().at(-1)!
    expect(field(form(), 'What').value).toBe('Planning')
    expect(addressValue(field(form(), 'Guests'))).toBe('Sushila Rao <sushila.rao@example.com>, bo@example.net')
    expect(within(form()).getByText('Times are in Europe/London.')).toBeTruthy()
    press(form(), 'Send')
    expect(await within(form()).findByText('Nothing has changed, so there is nothing to send.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    type(form(), 'Start', '10:00')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const first = outbox.items[0]!
    expect(first.message).toMatchObject({ change: { event: sentInvite.organised, sequence: 1 }, event: { start: '10:00', end: '11:00', zone: 'Europe/London' }, account: 'ada.lovelace@example.org' })
    // Undone before it was tried: nothing may have gone. The same change still, with its send id.
    act(() => void reopen(first.message.sendId))
    await waitFor(() => expect(forms()).toHaveLength(1))
    // Put back as the guests have it: nothing to send, though it was in the Outbox once.
    type(form(), 'Start', '08:00')
    press(form(), 'Send')
    expect(await within(form()).findByText('Nothing has changed, so there is nothing to send.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    type(form(), 'Start', '10:00')
    type(form(), 'Guests', 'bo@example.net')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ sendId: first.message.sendId, to: 'bo@example.net', change: { sequence: 1 } })
    expect(outbox.items[0]!.maybe).toBeUndefined()
    // One that may have gone, then edited: still one that may have.
    const maybe = { ...outbox.takeBack(first.message.sendId)!, tries: 1, maybe: true, state: { k: 'failed', error: 'x', uncertain: true } } as const
    takenBack.set(first.message.sendId, maybe)
    act(() => {
      const id = desk.openInstance('invite', { route: `outbox:${first.message.sendId}` })
      desk.setRoute(id, `outbox:${first.message.sendId}`)
    })
    await waitFor(() => expect(forms()).toHaveLength(1))
    type(form(), 'Where', 'Room 5')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.maybe).toBe(true)
    // Sent again as it was, undone, and only then changed: so it stays.
    act(() => void outbox.takeBack(first.message.sendId))
    takenBack.set(first.message.sendId, { ...maybe, state: { k: 'held', keyring: 'locked' } })
    const reopened = async () => {
      act(() => {
        const id = desk.openInstance('invite', { route: `outbox:${first.message.sendId}` })
        desk.setRoute(id, `outbox:${first.message.sendId}`)
      })
      await waitFor(() => expect(forms()).toHaveLength(1))
    }
    await reopened()
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.maybe).toBe(true)
    act(() => void reopen(first.message.sendId))
    await waitFor(() => expect(forms()).toHaveLength(1))
    type(form(), 'Where', 'Room 6')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.maybe).toBe(true)
    // Put back as the guests first had it: sent all the same, as they may have what that try said.
    act(() => void reopen(first.message.sendId))
    await waitFor(() => expect(forms()).toHaveLength(1))
    type(form(), 'Start', '08:00')
    type(form(), 'Where', 'Room 4')
    type(form(), 'Guests', 'Sushila Rao <sushila.rao@example.com>, bo@example.net')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ event: { start: '08:00', location: 'Room 4' } })
  })

  it('Change… (#301): guests who may have a later version are sent this one, though nothing here is changed', async () => {
    act(() => changeInvite({ ...sentInvite, unsure: true }))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ change: { event: sentInvite.organised, sequence: 1 }, event: { start: '08:00' } })
  })

  it('Change… (#241): one taken back after a restart is still that change, never a new invitation (#512)', async () => {
    act(() => changeInvite(sentInvite))
    const form = () => [...document.querySelectorAll<HTMLElement>('form.new-invite')].at(-1)!
    type(form(), 'Start', '10:00')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    // As it is kept and read again, by a page that knows nothing of the window it was changed in.
    const { state: _, ...kept } = JSON.parse(JSON.stringify(outbox.takeBack(outbox.items[0]!.message.sendId))) as Queued
    changing.clear()
    act(() => outbox.add(kept))
    act(() => void reopen(kept.message.sendId))
    expect(field(form(), 'Start').value).toBe('10:00')
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ sendId: kept.message.sendId, change: { event: sentInvite.organised, sequence: 1 }, event: { start: '10:00' } })
  })

  it('Change… (#241): a window come back without what it was changing closes, never a new invitation in its place', async () => {
    act(() => {
      const id = desk.openInstance('invite', { route: 'invite:change:gmail:ada.lovelace@example.org:o:lost' })
      desk.setRoute(id, 'invite:change:gmail:ada.lovelace@example.org:o:lost')
    })
    await waitFor(() => expect(desk.getState().stack.filter(w => w.startsWith('invite'))).toHaveLength(0))
    // One taken back from the Outbox, by Undo, before the page started again.
    act(() => {
      const id = desk.openInstance('invite', { route: 'outbox:lost-0000000-1' })
      desk.setRoute(id, 'outbox:lost-0000000-1')
    })
    await waitFor(() => expect(desk.getState().stack.filter(w => w.startsWith('invite'))).toHaveLength(0))
    expect(outbox.items).toHaveLength(0)
  })

  it('nothing to call it, no guests, an end before its start: said, and nothing sent', async () => {
    const form = open()
    type(form(), 'What', '')
    press(form(), 'Send')
    expect(await within(form()).findByText('Add what the meeting is.')).toBeTruthy()
    type(form(), 'Guests', 'bo@example.net')
    type(form(), 'What', 'Planning')
    // Put right, it is lifted.
    await waitFor(() => expect(within(form()).queryByText('Add what the meeting is.')).toBeNull())
    type(form(), 'Start', '10:00')
    type(form(), 'End', '09:00')
    press(form(), 'Send')
    expect(await within(form()).findByText('It ends before it starts. Choose a later time.')).toBeTruthy()
    type(form(), 'End', '11:00')
    type(form(), 'Guests', '')
    press(form(), 'Send')
    expect(await within(form()).findByText('Add someone to invite.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    press(form(), 'Cancel')
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(0)
    expect(outbox.items).toHaveLength(0)
  })

  const said = (input: HTMLInputElement) => (input.getAttribute('aria-describedby')?.split(' ') ?? []).map(id => document.getElementById(id)?.textContent ?? '').join(' ')

  it('a guest that isn’t an address: said beside Guests, the window open, the keyboard on its token (#245, #671)', async () => {
    const form = open()
    fill(form())
    type(form(), 'Guests', 'bo, Sushila Rao <sushila.rao@example.com>, ')
    press(form(), 'Send')
    const guests = field(form(), 'Guests')
    await waitFor(() => expect(said(guests)).toBe('“bo” isn’t an email address. Choose someone from the list or type a whole address.'))
    expect(guests.getAttribute('aria-invalid')).toBe('true')
    // On the token, which says what is wrong with it.
    expect(document.activeElement).toBe(tokenNamed(guests, 'bo'))
    expect(outbox.items).toHaveLength(0)
    expect(document.querySelectorAll('form.new-invite')).toHaveLength(1)
    // Another entry being typed isn't called wrong mid-word; the one named stays until it is changed.
    fireEvent.change(guests, { target: { value: 'ta' } })
    expect(said(field(form(), 'Guests'))).toBe('“bo” isn’t an email address. Choose someone from the list or type a whole address.')
    removeToken(guests, 'bo')
    await waitFor(() => expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBeNull())
    expect(form().querySelector('.desk-error')).toBeNull()
    // Sent again, the one now named is "ta", still typed; put right, it goes.
    press(form(), 'Send')
    await waitFor(() => expect(said(field(form(), 'Guests'))).toContain('“ta” isn’t an email address.'))
    expect(document.activeElement).toBe(field(form(), 'Guests'))
    fireEvent.change(field(form(), 'Guests'), { target: { value: 'bo@example.net' } })
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.to).toBe('Sushila Rao <sushila.rao@example.com>, bo@example.net')
  })

  it('Send’s key pressed in Guests itself, with no focus to move: what is wrong is read out (#245)', async () => {
    const form = open()
    fill(form())
    type(form(), 'Guests', 'bo')
    const guests = field(form(), 'Guests')
    guests.focus()
    act(() => void fireEvent.keyDown(guests, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    await waitFor(() => expect([...form().querySelectorAll('[role=status]')].map(s => s.textContent)).toContain('“bo” isn’t an email address. Choose someone from the list or type a whole address.'))
    // Made a token as typed before Send read it (#671), and the keyboard on it.
    expect(document.activeElement).toBe(tokenNamed(guests, 'bo'))
    expect(outbox.items).toHaveLength(0)
  })

  it('a named guest changed, then typed back: not said again until Send is pressed, as in Compose', async () => {
    const form = open()
    fill(form())
    type(form(), 'Guests', 'bo')
    press(form(), 'Send')
    await waitFor(() => expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBe('true'))
    type(form(), 'Guests', 'b')
    await waitFor(() => expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBeNull())
    type(form(), 'Guests', 'bo')
    await new Promise(r => setTimeout(r, 20))
    expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBeNull()
    expect(form().querySelector('.desk-error')).toBeNull()
  })

  it('commas alone in Guests, someone taken then deleted: no one to invite, said beside it', async () => {
    const form = open()
    fill(form())
    type(form(), 'Guests', ' , ')
    press(form(), 'Send')
    expect(await within(form()).findByText('Add someone to invite.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('guests that are only your own address: no one to invite, said beside Guests, the keyboard there (#262)', async () => {
    setOwnAddresses(['ada.lovelace@example.org'])
    try {
      const form = open()
      fill(form())
      type(form(), 'Guests', 'Ada Lovelace <Ada.Lovelace@example.org>')
      press(form(), 'Send')
      const guests = field(form(), 'Guests')
      await waitFor(() => expect(said(guests)).toBe('Add someone to invite.'))
      expect(guests.getAttribute('aria-invalid')).toBe('true')
      expect(document.activeElement).toBe(guests)
      expect(guests.selectionStart).toBe(guests.value.length)
      expect(outbox.items).toHaveLength(0)
      // Put right, it is lifted, and it goes.
      type(form(), 'Guests', 'Ada Lovelace <Ada.Lovelace@example.org>, bo@example.net')
      await waitFor(() => expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBeNull())
      press(form(), 'Send')
      await waitFor(() => expect(outbox.items).toHaveLength(1))
    } finally {
      setOwnAddresses([])
    }
  })

  it('from an account, its own address is who isn’t a guest, at Gmail dots and a +tag ignored (#262)', async () => {
    const sendId = crypto.randomUUID()
    act(() => outbox.add({ message: { to: 'Ada <a.d.a.lovelace+work@googlemail.com>', subject: 'Invitation: Planning', text: '', html: '', sendId, event: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00' }, account: 'ada.lovelace@gmail.com' }, route: 'invite', toShown: 'Ada', tries: 0 }))
    act(() => void reopen(sendId))
    await waitFor(() => expect(document.querySelectorAll('form.new-invite')).toHaveLength(1))
    const form = () => document.querySelector<HTMLElement>('form.new-invite')!
    press(form(), 'Send')
    await waitFor(() => expect(said(field(form(), 'Guests'))).toBe('Add someone to invite.'))
    expect(outbox.items).toHaveLength(0)
  })

  it('more guests than an invitation goes to: said beside Guests with how many to take out, read out from the field itself (#262)', async () => {
    const form = open()
    fill(form())
    const many = Array.from({ length: MAX_GUESTS + 2 }, (_, i) => `guest${i + 1}@example.net`)
    type(form(), 'Guests', many.join(', '))
    const guests = field(form(), 'Guests')
    guests.focus()
    act(() => void fireEvent.keyDown(guests, { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true }))
    const words = `Mail sends an invitation to ${MAX_GUESTS} guests at most. Take out 2.`
    await waitFor(() => expect(said(field(form(), 'Guests'))).toBe(words))
    expect([...form().querySelectorAll('[role=status]')].map(s => s.textContent)).toContain(words)
    expect(document.activeElement).toBe(field(form(), 'Guests'))
    expect(outbox.items).toHaveLength(0)
    // One taken out: still one too many, said as it is now.
    type(form(), 'Guests', many.slice(1).join(', '))
    await waitFor(() => expect(said(field(form(), 'Guests'))).toContain('Take out 1.'))
    type(form(), 'Guests', many.slice(2).join(', '))
    await waitFor(() => expect(field(form(), 'Guests').getAttribute('aria-invalid')).toBeNull())
    press(form(), 'Send')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })

  it('opens from the Message menu and from the button beside New message', async () => {
    const button = await screen.findByRole('button', { name: /invit/i })
    fireEvent.click(button)
    await waitFor(() => expect(document.querySelectorAll('form.new-invite')).toHaveLength(1))
    expect(button.getAttribute('title')).toBe('New invitation')
  })
})

/* New invitation's button (#268, #440): a plain button as New message is, so the same height and edge; "Invite" beside its
   icon in every look, the Mac's too, wherever the row has room for it as drawn (useFold), folding as New message does
   (#464); named "Invite" (WCAG 2.5.3), the tooltip "New invitation". */
describe('the New invitation button in each look', () => {
  afterEach(() => {
    cleanup()
    act(() => setLookChoice('auto'))
  })

  for (const look of ['mac', 'gnome', 'windows'] as const) {
    it(`on the ${look} look`, async () => {
      act(() => setLookChoice(look))
      render(<App />)
      await waitFor(() => expect(document.documentElement.dataset.look).toBe(look))
      // "Invite" in every look (#440), shown where the row has room (useFold), so the name is the word seen.
      const button = await screen.findByRole('button', { name: 'Invite' })
      expect(button.getAttribute('title')).toBe('New invitation')
      expect(screen.queryByRole('button', { name: 'New invitation' })).toBeNull()
      expect(button.dataset.intent).toBe(screen.getByRole('button', { name: /New message/ }).dataset.intent)
      expect(button.querySelector('.desk-button-icon')).toBeTruthy()
      expect(button.querySelector('.new-invite-label')?.textContent).toBe('Invite')
      expect(button.hasAttribute('data-icon-only')).toBe(false)
    })
  }

  // happy-dom lays nothing out: the row's width is given, and what each button needs at each step (fold.dom.test.tsx has
  // the measure). At every step both buttons show the same: icons and words, words, icons (#464).
  it('folds both buttons alike as the row is drawn narrower: icons and words, words only, icons only, and back (#440, #464)', async () => {
    const reports: (() => void)[] = []
    let frames: FrameRequestCallback[] = []
    vi.stubGlobal('ResizeObserver', class {
      constructor(report: () => void) {
        reports.push(report)
      }
      observe() {}
      disconnect() {}
    })
    vi.stubGlobal('requestAnimationFrame', (run: FrameRequestCallback) => frames.push(run))
    // What each step hides, from mail.css's own rules for the row: a part is hidden where a display:none rule matches it
    // (happy-dom's computed style doesn't follow a change to an ancestor's attribute).
    const rules = readFileSync('src/mail.css', 'utf8').replace(/\/\*[^]*?\*\//g, '')
    const hiding = [...rules.matchAll(/([^{}]+)\{([^}]*)\}/g)]
      .filter(([, , body]) => /display:\s*none/.test(body!))
      .flatMap(([, selectors]) => selectors!.split(',').map(selector => selector.trim()))
      .filter(selector => selector.startsWith('.mail-side-head[data-fold'))
      // Each a row's attribute and a part in it ("A B"), matched as the two (happy-dom's matches() misses this form).
      .map(selector => selector.split(/\s+/) as [string, string])
    expect(hiding.length).toBeGreaterThan(2)
    const shown = (part: Element) => !hiding.some(([row, own]) => part.matches(own) && part.closest(row) !== null)
    try {
      render(<App />)
      await screen.findByRole('button', { name: 'Invite' })
      const head = document.querySelector<HTMLElement>('.mail-side-head')!
      // What each button needs: 100 with its icon and words, 80 with its words, 28 with its icon (a square).
      const need = () => ({ undefined: 100, words: 80, icons: 28 })[String(head.dataset.fold) as 'words']
      let width = 400
      head.getBoundingClientRect = () => ({ width }) as DOMRect
      for (const button of head.children) {
        button.getBoundingClientRect = () => ({ width: need() }) as DOMRect
        button.getClientRects = () => [{}] as unknown as DOMRectList
        for (const part of button.children) part.getClientRects = () => [] as unknown as DOMRectList
      }
      const resize = (to: number) => act(() => {
        width = to
        reports.forEach(report => report())
        const run = frames
        frames = []
        run.forEach(frame => frame(0))
      })
      const message = screen.getByRole('button', { name: 'New message' })
      const invite = screen.getByRole('button', { name: 'Invite' })
      const icons = () => [message, invite].map(b => shown(b.querySelector('.desk-button-icon')!))
      const words = () => [message.querySelector('.new-message-label')!, invite.querySelector('.new-invite-label')!].map(shown)
      const states: [number, string | undefined, boolean, boolean][] = [[400, undefined, true, true], [190, 'words', false, true], [150, 'icons', true, false], [190, 'words', false, true], [400, undefined, true, true]]
      for (const [to, fold, icon, word] of states) {
        resize(to)
        expect(head.dataset.fold).toBe(fold)
        expect(icons()).toEqual([icon, icon])
        expect(words()).toEqual([word, word])
        // Named as they are seen, at every step; New message's tooltip only where its icon is all there is.
        expect(screen.getByRole('button', { name: 'New message' })).toBe(message)
        expect(screen.getByRole('button', { name: 'Invite' })).toBe(invite)
        expect(invite.getAttribute('title')).toBe('New invitation')
        expect(message.getAttribute('title')).toBe(fold === 'icons' ? 'New message' : null)
      }
    } finally {
      vi.unstubAllGlobals()
    }
  })
})

it('Cancel event on the made-up invitation (#241): held while it waits, and once it has gone the banner says Cancelled', async () => {
  const m = THREADS.flatMap(t => t.messages).find(x => x.id === 'm-roadmap-invite')!
  vi.useFakeTimers()
  try {
    render(<ToastProvider><OutboxToasts /><MessageInvite m={m} /></ToastProvider>)
    fireEvent.click(screen.getByRole('button', { name: 'Cancel event' }))
    expect(screen.getByText('Sending your cancellation')).toBeTruthy()
    expect(screen.getByText(/^Sending the cancellation to /)).toBeTruthy()
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Change…' }).disabled).toBe(true)
    await act(async () => void (await vi.advanceTimersByTimeAsync(10_000)))
    expect(screen.getByText('Cancelled')).toBeTruthy()
    expect(screen.getByText(/^Cancellation sent to /)).toBeTruthy()
    expect(screen.queryByRole('button', { name: 'Cancel event' })).toBeNull()
  } finally {
    vi.useRealTimers()
    cleanup()
  }
})

describe("the computer's own zone (#585)", () => {
  const was = process.env.TZ
  afterEach(() => {
    vi.restoreAllMocks()
    if (was === undefined) delete process.env.TZ
    else process.env.TZ = was
  })

  it('is its name; a bare offset, with its sign put right; none, for the service to say, where it has no name', () => {
    const at = (tz: string) => {
      process.env.TZ = tz
      return eventOf({ ...startingForm(), summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00' }).zone
    }
    expect(at('Australia/Sydney')).toBe('Australia/Sydney')
    expect(at('UTC')).toBe('UTC')
    // POSIX: ten hours behind UTC, whatever it looks like.
    expect(at('GMT+10')).toBe('UTC-10:00')
    expect(at('GMT-10')).toBe('UTC+10:00')
    // Never by the page's clock: in Mail's window it runs at UTC for these, and the wrong way round for those above.
    const clock = vi.spyOn(Date.prototype, 'getTimezoneOffset')
    expect(at('AEST-10')).toBeUndefined()
    expect(at('UTC-3')).toBeUndefined()
    vi.spyOn(Intl.DateTimeFormat.prototype, 'resolvedOptions').mockReturnValue({ timeZone: 'Etc/Unknown' } as Intl.ResolvedDateTimeFormatOptions)
    expect(ownZone()).toBeUndefined()
    expect(clock).not.toHaveBeenCalled()
  })
})
