import { describe, expect, it } from 'vitest'
import { outboxStatus } from './outboxView'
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

  it('never says more than the wait, though the clock it is given is old', () => {
    expect(outboxStatus(waiting(300_000), 0)).toBe('Sending in 10 s')
  })
})
