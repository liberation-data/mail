import { afterEach, describe, expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ToastProvider } from '@liberation-data/desk/react'
import type { Message } from './data'
import { addToCalendar, answerInvite, answersCounted, answersLine, cancelEvent, changeKey, changeWords, CANCELLED_IN_CALENDAR, dateEvent, dateSaid, datesOf, datesSaid, ownDates, guestSays, handOverAnswer, handOverFailedWords, inviteWhen, loadInvite, pendingAnswer, replyNote, replySubject, replyWords, watchAnswers } from './invites'
import type { Invite } from './invites'
import { answeredYes, answerWords, InviteBanner, meetingName } from './inviteBanner'
import { createOutbox, reopen } from './outbox'
import type { OutboxEvent, Queued } from './outbox'

/* Invitations (#227): the banner's states, the answer through the Outbox, and when in words. */

const invite: Invite = {
  method: 'request',
  cancelled: false,
  summary: 'Planning',
  allDay: false,
  start: '2026-12-21T21:00:00Z',
  end: '2026-12-21T22:00:00Z',
  startLocal: '2026-12-22T08:00',
  endLocal: '2026-12-22T09:00',
  zone: 'Australia/Sydney',
  location: null,
  link: 'https://meet.google.com/abc-defg-hij',
  organizer: { email: 'grace.hopper@example.com', name: 'Grace Hopper' },
  recurring: false,
  guests: 3,
  me: { email: 'ada.lovelace@example.org', name: 'Ada Lovelace' },
  answer: null,
  answeredAt: null,
  answerable: true,
  why: null,
  event: 'gmail:ada.lovelace@example.org:i:planning',
}
const m = { id: 'gmail:ada.lovelace@example.org:m:g1', from: 'grace', to: [], at: '2026-12-21T02:00:00Z', body: '' } as unknown as Message
const banner = (i: Invite, items: readonly Queued[] = []) => renderToStaticMarkup(<InviteBanner m={m} invite={i} items={items} />)
const queued = (state: Queued['state'], answer: 'accepted' | 'declined' = 'accepted'): Queued => ({
  message: { to: 'grace.hopper@example.com', subject: 'Accepted: Planning', text: '', html: '', sendId: 's1', invite: { message: m.id, answer } },
  route: '',
  toShown: 'Grace Hopper',
  event: invite.event,
  state,
  tries: 0,
})

describe('when, in words', () => {
  it("in the reader's own zone, and in the event's when its clock says otherwise", () => {
    expect(inviteWhen(invite, 'Australia/Sydney')).toEqual({ here: 'Tue 22 Dec, 8:00 am – 9:00 am', there: null })
    expect(inviteWhen(invite, 'Europe/London')).toEqual({ here: 'Mon 21 Dec, 9:00 pm – 10:00 pm', there: 'Tue 22 Dec, 8:00 am – 9:00 am Australia/Sydney' })
    // Outlook's zone names are said as they are written.
    expect(inviteWhen({ ...invite, zone: 'W. Europe Standard Time' }, 'Europe/London').there).toBe('Tue 22 Dec, 8:00 am – 9:00 am W. Europe Standard Time')
    // Etc's names have the sign the other way round from how a person reads it (#589).
    expect(inviteWhen({ ...invite, zone: 'Etc/GMT-11' }, 'Europe/London').there).toBe('Tue 22 Dec, 8:00 am – 9:00 am UTC+11:00')
    expect(inviteWhen({ ...invite, zone: 'Etc/GMT+3' }, 'Europe/London').there).toBe('Tue 22 Dec, 8:00 am – 9:00 am UTC-03:00')
    // UTC as written: the reader's zone alone.
    expect(inviteWhen({ ...invite, startLocal: null, endLocal: null, zone: null }, 'Europe/London').there).toBeNull()
  })

  it('an all-day event is its days, the same everywhere', () => {
    const day = { ...invite, allDay: true, start: '2026-12-26', end: '2026-12-27', startLocal: null, endLocal: null, zone: null }
    expect(inviteWhen(day, 'America/Los_Angeles')).toEqual({ here: 'Sat 26 Dec, all day', there: null })
    expect(inviteWhen({ ...day, end: '2026-12-28' }, 'Asia/Tokyo').here).toBe('Sat 26 Dec – Sun 27 Dec, all day')
  })
})

describe('the banner', () => {
  it('an event in the first or the last year the service reads, wherever the reader is', () => {
    const times = [
      { start: '0001-01-01T00:00:00Z', end: '0001-01-01T00:00:00Z', startLocal: '0000-12-31T19:00', endLocal: '0000-12-31T19:00' },
      { start: '9998-12-31T23:59:59Z', end: '9998-12-31T23:59:59Z', startLocal: '9999-01-01T13:59:59', endLocal: '9999-01-01T13:59:59' },
      { allDay: true, start: '0001-01-01', end: '0001-01-01', startLocal: null, endLocal: null, zone: null },
      { allDay: true, start: '9998-12-30', end: '9998-12-31', startLocal: null, endLocal: null, zone: null },
    ]
    for (const t of times) {
      expect(banner({ ...invite, ...t })).toContain('Planning')
      for (const zone of ['Pacific/Kiritimati', 'Etc/GMT+12', 'UTC']) expect(inviteWhen({ ...invite, ...t }, zone).here).toMatch(/^\w{3} \d+ \w{3,4}, /)
    }
  })

  it('one sent from Mail that repeats (#242): how, on every copy, and a guest’s answers for single dates under theirs', () => {
    const weekly: Invite = {
      ...invite, recurring: true, organised: 'o1', repeat: { every: 'weekly', until: '2027-06-29' },
      guestAnswers: [{ email: 'bo@example.net', name: 'Bo', answer: 'accepted', dates: [{ date: '2027-01-04T21:00:00Z', answer: 'declined' }, { date: '2027-01-11T21:00:00Z', answer: 'tentative' }] }, { email: 'kai@example.com', name: null, answer: null }],
    }
    const out = banner(weekly)
    // Its own weekday, whatever the reader's zone makes of it.
    expect(out).toContain('<p class="invite-repeats">Every week on Tuesday, until Tue 29 Jun 2027</p>')
    expect(out.match(/invite-guest-dates/g)).toHaveLength(1)
    expect(out).toContain('1 accepted, 1 hasn’t answered')
    expect(datesSaid(weekly.guestAnswers![0]!, 'Australia/Sydney')).toBe('Tue 5 Jan 2027: declined, Tue 12 Jan 2027: said maybe')
    expect(datesSaid(weekly.guestAnswers![1]!)).toBeNull()
    expect(datesSaid({ email: 'bo@example.net', name: null, answer: null, dates: [{ date: '2027-01-28', answer: 'accepted' }] }, 'America/Los_Angeles')).toBe('Thu 28 Jan 2027: accepted')
    expect(banner({ ...weekly, cancelled: true })).toContain('Every week on Tuesday')
    // Someone else's: said to repeat, as before.
    expect(banner({ ...invite, recurring: true })).toContain('Invitation to a repeating event')
    const reply: Invite = { ...weekly, method: 'reply', reply: { email: 'bo@example.net', name: 'Bo', answer: 'declined', date: '2027-01-04T21:00:00Z' } }
    expect(replyWords(reply, 'Australia/Sydney')).toBe('Bo declined one date: Planning, Tue 5 Jan 2027 8:00')
    expect(replyWords({ ...reply, reply: { ...reply.reply!, answer: 'tentative' } }, 'Australia/Sydney')).toBe('Bo said maybe to one date: Planning, Tue 5 Jan 2027 8:00')
    expect(replyWords({ ...reply, allDay: true, start: '2026-12-31', reply: { ...reply.reply!, date: '2027-01-28' } }, 'America/Los_Angeles')).toBe('Bo declined one date: Planning, Thu 28 Jan 2027')
    expect(banner(reply)).not.toContain('invite-reply-dates')
    // One reply for the whole and single dates (#576): each said.
    const several = banner({ ...weekly, method: 'reply', reply: { ...weekly.guestAnswers![0]! } })
    expect(several).toContain('Bo accepted: Planning')
    expect(several).toContain(`<p class="invite-reply-dates">${datesSaid(weekly.guestAnswers![0]!)}</p>`)
  })

  it('waiting for an answer: what, where, who, and the three answers, none pressed', () => {
    const out = banner(invite)
    expect(out).toContain('<h2 id="invite-gmail:ada.lovelace@example.org:m:g1-title" class="invite-title">Planning</h2>')
    expect(out).toContain('>Join with Google Meet</a>')
    expect(out).toContain('href="https://meet.google.com/abc-defg-hij" target="_blank" rel="noopener noreferrer nofollow"')
    expect(out).toContain('Organised by Grace Hopper · 3 guests')
    expect((out.match(/aria-pressed="false"/g) ?? []).length).toBe(3)
    expect(out).toContain('>Accept<')
    expect(out).toContain('>Maybe<')
    expect(out).toContain('>Decline<')
    expect(out).toContain('You haven’t answered yet')
  })

  it('answered: that answer pressed and said', () => {
    const out = banner({ ...invite, answer: 'tentative' })
    expect(out).toMatch(/aria-pressed="true"[^>]*>(<[^>]+>)*Maybe/)
    expect(out).toContain('You said maybe')
  })

  it('an answer in the Outbox: the buttons wait, and it says what is going', () => {
    const out = banner(invite, [queued({ k: 'waiting', until: 0 })])
    expect((out.match(/disabled=""/g) ?? []).length).toBe(3)
    expect(out).toContain('Sending your answer: Accepted')
    expect(answerWords(invite, queued({ k: 'failed', error: 'x', uncertain: false }, 'declined'))).toBe('Your answer (Declined) wasn’t sent. See the Outbox.')
    expect(answerWords(invite, queued({ k: 'failed', error: 'x', uncertain: true }))).toBe('Your answer (Accepted) may have been sent. See the Outbox.')
  })

  it("another copy of the event's answer in the Outbox: this copy's buttons wait too, and another press adds nothing", () => {
    const copy = { ...m, id: 'gmail:ada.lovelace@example.org:m:g2' } as Message
    const going = queued({ k: 'waiting', until: 0 })
    const out = renderToStaticMarkup(<InviteBanner m={copy} invite={invite} items={[going]} />)
    expect((out.match(/disabled=""/g) ?? []).length).toBe(3)
    expect(out).toContain('Sending your answer: Accepted')
    // Another event's answer holds nothing.
    expect(renderToStaticMarkup(<InviteBanner m={copy} invite={{ ...invite, event: 'other' }} items={[going]} />)).not.toContain('disabled=""')
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    answerInvite(m, invite, 'accepted', box, 'send-c1')
    answerInvite(copy, invite, 'declined', box, 'send-c2')
    expect(box.items.map(i => i.message.sendId)).toEqual(['send-c1'])
  })

  it('an older copy: no buttons, and where the newest is', () => {
    const why = 'This invitation has been updated. The newest one is in this conversation.'
    const out = banner({ ...invite, answerable: false, why })
    expect(out).not.toContain('Accept')
    expect(out).toContain(why)
  })

  it('cancelled: said, with no answers', () => {
    const out = banner({ ...invite, cancelled: true, method: 'cancel', answerable: false })
    expect(out).toContain('class="invite cancelled"')
    expect(out).toContain('>Cancelled<')
    expect(out).not.toContain('Accept')
  })

  it("not this person's to answer: no buttons, and why in words", () => {
    const why = 'This invitation doesn’t list ada@example.org as a guest, so it can’t be answered from here.'
    const out = banner({ ...invite, me: null, answerable: false, why })
    expect(out).not.toContain('Accept')
    expect(out).toContain(why)
  })

  it('names the meeting service, not the address', () => {
    expect(meetingName('https://us02web.zoom.us/j/123')).toBe('Join with Zoom')
    expect(meetingName('https://teams.microsoft.com/l/meetup-join/x')).toBe('Join with Microsoft Teams')
    expect(meetingName('https://zoom.us/j/123')).toBe('Join with Zoom')
    expect(meetingName('https://made-up.webex.com/meet/x')).toBe('Join with Webex')
    expect(meetingName('https://video.example/room')).toBe('Join at video.example')
    // Another site's, though its name ends the same.
    expect(meetingName('https://roomzoom.us/j/123')).toBe('Join at roomzoom.us')
    expect(meetingName('https://mywebex.com/meet/x')).toBe('Join at mywebex.com')
  })
})

describe('an answer goes through the Outbox', () => {
  it('a press queues one send naming the message and the answer; another press meanwhile adds nothing', () => {
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    answerInvite(m, invite, 'accepted', box, 'send-1')
    answerInvite(m, invite, 'declined', box, 'send-2')
    expect(box.items).toHaveLength(1)
    const item = box.items[0]!
    expect(item.message).toEqual({ to: 'grace.hopper@example.com', subject: 'Accepted: Planning', text: '', html: '', sendId: 'send-1', invite: { message: m.id, answer: 'accepted' } })
    expect(item.toShown).toBe('Grace Hopper')
    expect(item.event).toBe(invite.event)
    expect(pendingAnswer(box.items, m.id)).toBe(item)
    // Nothing for one that can't be answered.
    answerInvite({ ...m, id: 'other' }, { ...invite, answerable: false }, 'accepted', box, 'send-3')
    expect(box.items).toHaveLength(1)
  })

  it('Undo takes it out, opening no Compose window', () => {
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    answerInvite(m, invite, 'declined', box, 'send-4')
    expect(reopen('send-4', box)).toBe(true)
    expect(box.items).toHaveLength(0)
  })

  it('sent once, after the wait, and told to the banner', async () => {
    vi.useFakeTimers()
    try {
      const send = vi.fn(async () => ({ sent: true as const, id: 'x' }))
      const box = createOutbox({ send, undoSeconds: 1 })
      const told = vi.fn()
      const stop = watchAnswers(box)
      const off = box.watch(e => e.kind === 'sent' && told(e.item.message.invite))
      answerInvite(m, invite, 'accepted', box, 'send-5')
      expect(send).not.toHaveBeenCalled()
      await vi.advanceTimersByTimeAsync(1000)
      expect(send).toHaveBeenCalledTimes(1)
      expect(told).toHaveBeenCalledWith({ message: m.id, answer: 'accepted' })
      stop()
      off()
    } finally {
      vi.useRealTimers()
    }
  })

  it('the subject the Outbox shows', () => {
    expect(replySubject(invite, 'tentative')).toBe('Maybe: Planning')
    expect(replySubject({ ...invite, summary: null }, 'declined')).toBe('Declined: (no title)')
  })
})

it('asks the service once for a message, and a failure is no invitation', async () => {
  const fetcher = vi.fn(async () => new Response(JSON.stringify({ invite }), { status: 200 }))
  expect(await loadInvite('gmail:a@x.org:m:1', fetcher as unknown as typeof fetch)).toEqual(invite)
  expect(await loadInvite('gmail:a@x.org:m:1', fetcher as unknown as typeof fetch)).toEqual(invite)
  expect(fetcher).toHaveBeenCalledTimes(1)
  expect(fetcher).toHaveBeenCalledWith('/api/invites/gmail%3Aa%40x.org%3Am%3A1')
  const failing = vi.fn(async () => new Response('{}', { status: 500 }))
  expect(await loadInvite('gmail:a@x.org:m:2', failing as unknown as typeof fetch)).toBeNull()
})

it("an answer that goes asks again for every copy of its event, so each shows the answer kept", async () => {
  const fetcher = vi.fn(async () => new Response(JSON.stringify({ invite }), { status: 200 }))
  const f = fetcher as unknown as typeof fetch
  await loadInvite('gmail:a@x.org:m:c1', f)
  await loadInvite('gmail:a@x.org:m:c2', f)
  expect(fetcher).toHaveBeenCalledTimes(2)
  const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }), undoSeconds: 0 })
  const stop = watchAnswers(box)
  const sent = new Promise<void>(done => box.watch(e => e.kind === 'sent' && done()))
  answerInvite({ ...m, id: 'gmail:a@x.org:m:c1' } as Message, invite, 'accepted', box, 'send-again-1')
  await sent
  stop()
  await loadInvite('gmail:a@x.org:m:c1', f)
  await loadInvite('gmail:a@x.org:m:c2', f)
  expect(fetcher).toHaveBeenCalledTimes(4)
})

describe('an invitation sent from Mail (#238)', () => {
  const ours: Invite = {
    ...invite,
    organizer: { email: 'ada.lovelace@example.org', name: 'Ada Lovelace' },
    answerable: false,
    organised: 'gmail:ada.lovelace@example.org:o:0123456789abcdef0123456789abcdef',
    guestAnswers: [
      { email: 'sushila.rao@example.com', name: 'Sushila Rao', answer: 'accepted' },
      { email: 'bo@example.net', name: null, answer: null },
    ],
  }
  /** Every Tuesday; one date moved, one changed in its words alone, one cancelled (#567). */
  const weekly: Invite = {
    ...ours, recurring: true, sequence: 3, repeat: { every: 'weekly' },
    planned: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', zone: 'Australia/Sydney', repeat: { every: 'weekly' } },
    dates: [
      { day: '2026-12-22', date: '2026-12-21T21:00:00Z', start: '2026-12-21T21:00:00Z', end: '2026-12-21T22:00:00Z' },
      { day: '2026-12-29', date: '2026-12-28T21:00:00Z', start: '2026-12-28T21:00:00Z', end: '2026-12-28T22:00:00Z', event: { summary: 'Planning, in short', date: '2026-12-29', start: '08:00', end: '09:00' } },
      { day: '2027-01-05', date: '2027-01-04T21:00:00Z', start: '2027-01-05T23:00:00Z', end: '2027-01-06T00:00:00Z', event: { summary: 'Planning', date: '2027-01-06', start: '10:00', end: '11:00' } },
      { day: '2027-01-12', date: '2027-01-11T21:00:00Z', start: '2027-01-11T21:00:00Z', end: '2027-01-11T22:00:00Z', cancelled: true },
    ],
  }

  it('one date changed or cancelled on its own (#567): said on the whole event’s copy, not on its own; a cancelled one can’t be chosen', () => {
    expect(weekly.dates!.map(d => dateSaid(weekly, d, 'Australia/Sydney'))).toEqual(['Tue 22 Dec 2026', 'Tue 29 Dec 2026: changed', 'Tue 5 Jan 2027: now Wed 6 Jan, 10:00 am – 11:00 am', 'Tue 12 Jan 2027: cancelled'])
    expect(ownDates(weekly)).toHaveLength(3)
    expect(banner(weekly)).toContain('<li>Tue 12 Jan 2027: cancelled</li>')
    expect(banner(weekly)).toContain('Cancel event…')
    expect(datesOf(weekly).map(d => d.day)).toEqual(['2026-12-22', '2026-12-29', '2027-01-05'])
    const one = banner({ ...weekly, day: '2027-01-05' })
    expect(one).toContain('One date of your invitation')
    expect(one).not.toContain('invite-own-dates')
    // A single meeting: nothing to ask.
    expect(datesOf({ ...weekly, dates: null })).toEqual([])
  })

  it('a date of an all-day event keeps its days, over a month’s end (#567)', () => {
    expect(dateEvent({ summary: 'Stocktake', date: '2026-12-30', endDate: '2027-01-01', allDay: true, repeat: { every: 'monthly' } }, '2027-01-30')).toEqual({ summary: 'Stocktake', date: '2027-01-30', endDate: '2027-02-01', allDay: true })
  })

  it('one date cancelled doesn’t say the whole event was (#567)', () => {
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    cancelEvent(weekly, '2026-12-22', false, box, 'cancel-date')
    expect(box.items[0]!.message.cancel).toEqual({ event: weekly.organised, sequence: 3, date: '2026-12-22' })
    // Held for the event, whichever date is meant.
    cancelEvent(weekly, undefined, false, box, 'cancel-all')
    expect(box.items).toHaveLength(1)
    expect(changeKey({ event: 'e', sequence: 3, date: '2026-12-22' })).toBe('2026-12-22/e')
  })

  it('one date cancelled is to its own guests (#619)', () => {
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    const alone = { ...weekly, dates: weekly.dates!.map(d => (d.day === '2026-12-29' ? { ...d, guests: [{ email: 'cy@example.net', name: 'Cy Dale' }] } : d)) }
    cancelEvent(alone, '2026-12-29', false, box, 'cancel-alone')
    expect(box.items[0]!.message.to).toContain('cy@example.net')
    expect(box.items[0]!.toShown).toBe('Cy Dale')
  })

  const native = (globalThis as { mailNative?: unknown })
  afterEach(() => void delete native.mailNative)

  it('its copy in Sent: who answered what, and who hasn’t; no answer buttons', () => {
    const out = banner(ours)
    expect(out).toContain('Your invitation')
    expect(out).toContain('1 accepted, 1 hasn’t answered')
    expect(out).toContain('<span class="invite-guest">Sushila Rao</span><span class="invite-guest-answer">Accepted</span>')
    expect(out).toContain('<span class="invite-guest">bo@example.net</span><span class="invite-guest-answer">No answer yet</span>')
    expect(out).not.toContain('>Accept<')
    // In a browser tab, nothing to add it with.
    expect(out).not.toContain('Add to calendar')
  })

  it('in the desktop app, Add to calendar, saying what it does; it hands over the event and nothing else', async () => {
    const asked: string[] = []
    native.mailNative = { addToCalendar: async (e: string) => (asked.push(e), { ok: true }) }
    const out = renderToStaticMarkup(<ToastProvider><InviteBanner m={m} invite={ours} items={[]} /></ToastProvider>)
    expect(out).toContain('>Add to calendar<')
    expect(out).toContain('Opens it in your calendar app to add it.')
    expect(await addToCalendar(ours.organised!)).toBeNull()
    expect(asked).toEqual([ours.organised])
    native.mailNative = { addToCalendar: async () => ({ ok: false, error: 'No calendar app on this computer opens events.' }) }
    expect(await addToCalendar(ours.organised!)).toBe('No calendar app on this computer opens events.')
  })

  it('a guest’s reply: one line, who answered what and when, no buttons', () => {
    const reply: Invite = { ...ours, method: 'reply', guestAnswers: null, reply: { email: 'sushila.rao@example.com', name: 'Sushila Rao', answer: 'accepted' } }
    expect(replyWords(reply, 'Australia/Sydney')).toBe('Sushila Rao accepted: Planning, Tue 22 Dec 8:00')
    expect(replyWords({ ...reply, reply: { ...reply.reply!, answer: 'tentative' } }, 'Australia/Sydney')).toBe('Sushila Rao said maybe: Planning, Tue 22 Dec 8:00')
    const out = banner(reply)
    expect(out).toContain('Answer to your invitation')
    expect(out).not.toContain('<button')
  })

  it('passed on to someone else (#244): who it went to, and that their answer isn’t counted', () => {
    const passed: Invite = { ...ours, method: 'reply', guestAnswers: null, reply: { email: 'bo@example.net', name: 'Bo', answer: null, passedTo: { email: 'kai@example.com', name: 'Kai Lee' } } }
    expect(replyWords(passed, 'Australia/Sydney')).toBe('Bo passed it on to Kai Lee: Planning, Tue 22 Dec 8:00')
    expect(replyNote(passed)).toBe('Mail counts only a guest’s own answer, so an answer from Kai Lee won’t be counted.')
    expect(banner(passed)).toContain('<p class="invite-why">Mail counts only a guest’s own answer, so an answer from Kai Lee won’t be counted.</p>')
    const forBo: Invite = { ...passed, reply: { email: 'kai@example.com', name: null, answer: 'accepted', answeredFor: { email: 'bo@example.net', name: 'Bo' } } }
    expect(replyWords(forBo, 'Australia/Sydney')).toBe('kai@example.com accepted for Bo: Planning, Tue 22 Dec 8:00')
    expect(replyNote(forBo)).toBe('kai@example.com isn’t on the guest list, so this answer isn’t counted: Mail counts only a guest’s own.')
    expect(replyWords({ ...forBo, reply: { ...forBo.reply!, answer: null } }, 'Australia/Sydney')).toBe('kai@example.com answered for Bo: Planning, Tue 22 Dec 8:00')
    // A guest's own answer has no note.
    expect(replyNote({ ...passed, reply: { email: 'bo@example.net', name: 'Bo', answer: 'declined' } })).toBeNull()
    expect(banner({ ...passed, reply: { email: 'bo@example.net', name: 'Bo', answer: 'declined' } })).not.toContain('invite-why')
    // On the copy in Sent, beside the guest.
    expect(guestSays({ email: 'bo@example.net', name: 'Bo', answer: null, passedTo: { email: 'kai@example.com', name: null } })).toBe('No answer yet · passed on to kai@example.com')
    expect(guestSays({ email: 'bo@example.net', name: 'Bo', answer: 'accepted', passedTo: null })).toBe('Accepted')
    const out = banner({ ...ours, guestAnswers: [{ email: 'bo@example.net', name: 'Bo', answer: null, passedTo: { email: 'kai@example.com', name: 'Kai Lee' } }] })
    expect(out).toContain('<span class="invite-guest">Bo</span><span class="invite-guest-answer">No answer yet · passed on to Kai Lee</span>')
  })

  it('a guest’s answer counted by the service (#244) asks again for the Sent copies of that event, and only those', async () => {
    let shown: Invite = ours
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ invite: shown }), { status: 200 }))
    const f = fetcher as unknown as typeof fetch
    const theirs = vi.fn(async () => new Response(JSON.stringify({ invite }), { status: 200 }))
    expect((await loadInvite('gmail:ada.lovelace@example.org:m:sent1', f))?.guestAnswers?.[0]?.answer).toBe(ours.guestAnswers![0]!.answer)
    await loadInvite('gmail:a@x.org:m:other', theirs as unknown as typeof fetch)
    // Another event's: nothing asked again.
    answersCounted(['gmail:ada.lovelace@example.org:o:ffff'])
    await loadInvite('gmail:ada.lovelace@example.org:m:sent1', f)
    expect(fetcher).toHaveBeenCalledTimes(1)
    shown = { ...ours, guestAnswers: ours.guestAnswers!.map(g => ({ ...g, answer: 'declined' as const })) }
    answersCounted([ours.organised!])
    expect((await loadInvite('gmail:ada.lovelace@example.org:m:sent1', f))?.guestAnswers?.every(g => g.answer === 'declined')).toBe(true)
    expect(fetcher).toHaveBeenCalledTimes(2)
    // After the stream dropped (null): every Sent copy, not a guest's own invitation.
    answersCounted(null)
    await loadInvite('gmail:ada.lovelace@example.org:m:sent1', f)
    await loadInvite('gmail:a@x.org:m:other', theirs as unknown as typeof fetch)
    expect(fetcher).toHaveBeenCalledTimes(3)
    expect(theirs).toHaveBeenCalledTimes(1)
  })

  it('asked again (#244) and the service fails: the banner keeps what it showed, not none', async () => {
    const id = 'gmail:ada.lovelace@example.org:m:sent2'
    await loadInvite(id, (async () => new Response(JSON.stringify({ invite: ours }), { status: 200 })) as unknown as typeof fetch)
    answersCounted([ours.organised!])
    expect(await loadInvite(id, (async () => new Response('{}', { status: 503 })) as unknown as typeof fetch)).toEqual(ours)
    answersCounted(null)
    expect(await loadInvite(id, (async () => Promise.reject(new TypeError('offline'))) as unknown as typeof fetch)).toEqual(ours)
  })

  it('changed or cancelled (#241): its two buttons, held while either is in the Outbox; the cancellation waits for Undo, once', () => {
    const planned = { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00', zone: 'Australia/Sydney' }
    const on: Invite = { ...ours, sequence: 2, planned }
    expect(banner(ours)).not.toContain('Cancel event')
    expect(banner(on)).toContain('>Change…<')
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    cancelEvent(on, undefined, false, box, 'cancel-1')
    cancelEvent(on, undefined, false, box, 'cancel-2')
    expect(box.items).toHaveLength(1)
    expect(box.items[0]!.message).toMatchObject({ sendId: 'cancel-1', to: 'Sushila Rao <sushila.rao@example.com>, bo@example.net', cancel: { event: ours.organised, sequence: 2 } })
    const held = renderToStaticMarkup(<ToastProvider><InviteBanner m={m} invite={on} items={box.items} /></ToastProvider>)
    expect(held.match(/disabled=""/g)).toHaveLength(2)
    expect(held).toContain('Sending your cancellation')
    const item = box.items[0]!
    expect(changeWords({ ...item, state: { k: 'held', keyring: 'locked' } })).toBe('Your cancellation waits in the Outbox')
    expect(changeWords({ ...item, state: { k: 'failed', error: 'x', uncertain: true } })).toBe('Your cancellation may have been sent. See the Outbox.')
    expect(changeWords({ ...item, message: { ...item.message, cancel: undefined, change: { event: 'e', sequence: 0 } }, state: { k: 'failed', error: 'x', uncertain: false } })).toBe('Your change wasn’t sent. See the Outbox.')
    // Undo: out of the Outbox, nothing opened.
    expect(reopen('cancel-1', box)).toBe(true)
    expect(box.items).toHaveLength(0)
    const off = banner({ ...on, cancelled: true, planned: null, sequence: null, guestAnswers: null })
    expect(off).toContain('Cancelled')
    expect(off).not.toContain('Cancel event')
  })

  it('cancelled (#241): every copy of the event asks again, an older one the service names no event for too', async () => {
    const uid = 'gmail:ada.lovelace@example.org:i:cancelled-copies'
    const newest: Invite = { ...ours, event: uid, organised: 'gmail:ada.lovelace@example.org:o:cancelled-copies', sequence: 1, planned: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00' } }
    const older: Invite = { ...invite, event: uid, answerable: false, why: 'You’ve changed this invitation since. The newest one is in Sent.' }
    const serving = (i: Invite) => vi.fn(async () => new Response(JSON.stringify({ invite: i }), { status: 200 }))
    const [a, b, c] = [serving(newest), serving(older), serving({ ...invite, event: 'gmail:ada.lovelace@example.org:i:another' })]
    const load = async () => {
      await loadInvite('gmail:ada.lovelace@example.org:m:copy-new', a as unknown as typeof fetch)
      await loadInvite('gmail:ada.lovelace@example.org:m:copy-old', b as unknown as typeof fetch)
      await loadInvite('gmail:ada.lovelace@example.org:m:copy-other', c as unknown as typeof fetch)
    }
    await load()
    vi.useFakeTimers()
    const box = createOutbox({ send: async () => ({ sent: true, id: 'x' }) })
    const stop = watchAnswers(box)
    cancelEvent(newest, undefined, false, box, 'cancel-copies')
    await vi.advanceTimersByTimeAsync(10_000)
    stop()
    vi.useRealTimers()
    await load()
    expect([a, b, c].map(f => f.mock.calls.length)).toEqual([2, 2, 1])
  })

  it('a change that may have gone (#301): its event is asked about again, so the next Change… knows', async () => {
    const event = 'gmail:ada.lovelace@example.org:o:unsure-copies'
    const mine: Invite = { ...ours, organised: event, sequence: 0, planned: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00' } }
    const fetcher = vi.fn(async () => new Response(JSON.stringify({ invite: { ...mine, unsure: fetcher.mock.calls.length > 1 } }), { status: 200 }))
    const load = () => loadInvite('gmail:ada.lovelace@example.org:m:unsure', fetcher as unknown as typeof fetch)
    expect((await load())?.unsure).toBe(false)
    vi.useFakeTimers()
    const box = createOutbox({ send: async () => ({ sent: false, error: 'x', uncertain: true }) })
    const stop = watchAnswers(box)
    cancelEvent(mine, undefined, false, box, 'cancel-unsure')
    await vi.advanceTimersByTimeAsync(10_000)
    stop()
    vi.useRealTimers()
    expect((await load())?.unsure).toBe(true)
  })

  it('the answers in a line', () => {
    const g = (answer: Invite['answer']) => ({ email: 'x@example.com', name: null, answer })
    expect(answersLine([g('accepted'), g('accepted'), g('declined'), g(null), g(null)])).toBe('2 accepted, 1 declined, 2 haven’t answered')
    expect(answersLine([g('tentative')])).toBe('1 said maybe')
  })
})

describe('an invitation answered yes or maybe (#289)', () => {
  const native = globalThis as { mailNative?: unknown }
  afterEach(() => void delete native.mailNative)
  const calendar = 'imap:ada.lovelace@example.org:i:0123456789abcdef0123456789abcdef'
  const desktop = () => {
    const asked: string[] = []
    native.mailNative = { addToCalendar: async (e: string) => (asked.push(e), { ok: true }) }
    return asked
  }

  it('the event goes to the calendar app once the answer has gone, after the wait for Undo, not at the press', async () => {
    vi.useFakeTimers()
    try {
      const asked = desktop()
      const box = createOutbox({ send: async () => ({ sent: true as const, id: 'x', calendar }), undoSeconds: 1 })
      const told: (string | null)[] = []
      const off = box.watch(e => void handOverAnswer(e)?.then(why => told.push(why)))
      answerInvite(m, invite, 'accepted', box, 'send-h1')
      await vi.advanceTimersByTimeAsync(500)
      expect(asked).toEqual([])
      await vi.advanceTimersByTimeAsync(500)
      expect(asked).toEqual([calendar])
      expect(told).toEqual([null])

      // Undone in time: nothing goes, to the organiser or the calendar app.
      answerInvite(m, invite, 'tentative', box, 'send-h2')
      expect(reopen('send-h2', box)).toBe(true)
      await vi.advanceTimersByTimeAsync(2000)
      expect(asked).toEqual([calendar])
      off()
    } finally {
      vi.useRealTimers()
    }
  })

  const sent = (over: Partial<OutboxEvent> = {}): OutboxEvent => ({ kind: 'sent', item: queued({ k: 'sending' }), answered: calendar, ...over })

  it('nothing for an answer the service names no event for (Decline, or a provider that keeps its own calendar), any other send, or in a browser tab', () => {
    const asked = desktop()
    expect(handOverAnswer(sent({ answered: undefined, item: queued({ k: 'sending' }, 'declined') }))).toBeNull()
    expect(handOverAnswer(sent({ kind: 'failed' }))).toBeNull()
    expect(handOverAnswer(sent({ item: { ...queued({ k: 'sending' }), message: { to: 'x@example.org', subject: 'Hi', text: '', html: '', sendId: 's2' } } }))).toBeNull()
    expect(asked).toEqual([])
    delete native.mailNative
    expect(handOverAnswer(sent())).toBeNull()
  })

  it('one that can’t go says why, after saying the answer went', async () => {
    native.mailNative = { addToCalendar: async () => ({ ok: false, error: 'No calendar app on this computer opens events.' }) }
    const why = await handOverAnswer(sent())
    expect(why).toBe('No calendar app on this computer opens events.')
    expect(handOverFailedWords(why!)).toBe('Your answer was sent. No calendar app on this computer opens events.')
  })

  it('the banner offers Add to calendar again beside a yes or maybe handed over, in the desktop app only', () => {
    desktop()
    const yes: Invite = { ...invite, event: calendar, answer: 'accepted', handedOver: true }
    const shown = (i: Invite, items: readonly Queued[] = []) => renderToStaticMarkup(<ToastProvider><InviteBanner m={m} invite={i} items={items} /></ToastProvider>)
    expect(shown(yes)).toContain('>Add to calendar<')
    expect(shown({ ...yes, answer: 'tentative' })).toContain('>Add to calendar<')
    expect(shown({ ...yes, answer: 'declined' })).not.toContain('Add to calendar')
    // Not handed over: answered elsewhere, or the provider's own calendar has it.
    expect(shown({ ...yes, handedOver: false })).not.toContain('Add to calendar')
    // Not while another answer waits in the Outbox.
    expect(answeredYes(yes, queued({ k: 'waiting', until: 0 }))).toBe(false)
    expect(answeredYes(yes, undefined, false)).toBe(false)
    delete native.mailNative
    expect(shown(yes)).not.toContain('Add to calendar')
  })

  it('a cancellation of an event handed over says to remove it from the calendar; one never handed over says nothing of it', () => {
    desktop()
    const cancelled: Invite = { ...invite, method: 'cancel', cancelled: true, answerable: false, handedOver: true }
    expect(banner(cancelled)).toContain(CANCELLED_IN_CALENDAR)
    expect(banner({ ...cancelled, handedOver: false })).not.toContain(CANCELLED_IN_CALENDAR)
    delete native.mailNative
    expect(banner(cancelled)).not.toContain(CANCELLED_IN_CALENDAR)
  })
})
