import { describe, expect, it } from 'vitest'
import { cameBackWords, invitationSentWords, outboxStatus } from './outboxView'
import type { Queued } from './outbox'

const waiting = (until: number): Queued => ({
  message: { to: 'tess@example.org', subject: 'Hi', text: '', html: '', sendId: 'id-0000000000000001' },
  route: 'new',
  toShown: 'tess@example.org',
  state: { k: 'waiting', until },
  tries: 0,
})

describe('what a message in the Outbox is doing', () => {
  it('counts down the wait', () => {
    expect(outboxStatus(waiting(10_000), 1_500)).toBe('Sending in 9 s')
    expect(outboxStatus(waiting(10_000), 10_000)).toBe('Sending…')
  })

  it("says it wasn't sent only when that is sure", () => {
    const failed = (uncertain: boolean): Queued => ({ ...waiting(0), state: { k: 'failed', error: 'Why.', uncertain } })
    expect(outboxStatus(failed(false), 0)).toBe('Not sent. Why.')
    expect(outboxStatus(failed(true), 0)).toBe('May have been sent. Why.')
  })

  it('says a send that takes long is still going, and how long so far (#664)', () => {
    const sending = (since: number | undefined, files = false): Queued => ({
      ...waiting(0),
      message: { ...waiting(0).message, ...(files ? { attachments: ['f1'] } : {}) },
      state: since === undefined ? { k: 'sending' } : { k: 'sending', since },
    })
    expect(outboxStatus(sending(1_000), 10_999)).toBe('Sending…')
    expect(outboxStatus(sending(1_000), 11_000)).toBe('Still sending, 10 s so far.')
    expect(outboxStatus(sending(1_000, true), 61_000)).toBe('Still sending, 60 s so far. A message with files can take a few minutes.')
    expect(outboxStatus(sending(undefined), 600_000)).toBe('Sending…')
  })

  it('never says more than the wait, though the clock it is given is old', () => {
    expect(outboxStatus(waiting(300_000), 0)).toBe('Sending in 10 s')
  })
})

it('says that messages are open again after the window died, and that sending them is safe', () => {
  expect(cameBackWords(1)).toContain('A message you had sent may not have gone, so it’s open again.')
  expect(cameBackWords(2)).toContain('2 messages you had sent may not have gone, so they’re open again.')
})

it('offers Add to calendar once an invitation sent from Mail has gone, in the desktop app only (#238)', () => {
  const sent: Queued = { ...waiting(0), toShown: 'Sushila Rao', message: { ...waiting(0).message, event: { summary: 'Planning', date: '2026-12-22', start: '08:00', end: '09:00' } } }
  expect(invitationSentWords(sent, 'a:o:0123', true)).toBe('Invitation sent to Sushila Rao. Add to calendar opens it in your calendar app to add it.')
  expect(invitationSentWords({ ...sent, message: { ...sent.message, change: { event: 'a:o:0123', sequence: 0 } } }, 'a:o:0123', true)).toMatch(/^Change sent to Sushila Rao\. /)
  expect(invitationSentWords(sent, 'a:o:0123', false)).toBeNull()
  expect(invitationSentWords(sent, undefined, true)).toBeNull()
  expect(invitationSentWords(waiting(0), 'a:o:0123', true)).toBeNull()
})
