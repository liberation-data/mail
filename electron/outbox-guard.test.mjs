import { describe, expect, it, vi } from 'vitest'
import guard from './outbox-guard.cjs'
const { createOutboxGuard, outboxQuestion } = guard

describe('leaving with messages in the Outbox', () => {
  it('goes ahead when nothing waits, without asking', () => {
    const ask = vi.fn()
    expect(createOutboxGuard(ask).mayLeave('quit')).toBe(true)
    expect(ask).not.toHaveBeenCalled()
  })

  it('asks while something waits, with Cancel the default, and stays on Cancel', () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    g.report(2)
    expect(g.mayLeave('quit')).toBe(false)
    expect(ask).toHaveBeenCalledWith(outboxQuestion(2, 'quit'))
    const q = outboxQuestion(2, 'quit')
    expect(q.buttons[q.defaultId]).toBe('Cancel')
    expect(q.cancelId).toBe(q.defaultId)
  })

  it('leaves on Quit anyway, and asks only once on the way out', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    g.report(1)
    expect(g.mayLeave('quit')).toBe(true)
    expect(g.mayLeave('close')).toBe(true)
    expect(ask).toHaveBeenCalledTimes(1)
  })

  it('asks again once the Outbox has emptied and filled since', () => {
    const ask = vi.fn(() => 1)
    const g = createOutboxGuard(ask)
    g.report(1)
    g.mayLeave('close')
    g.report(0)
    g.report(1)
    g.mayLeave('close')
    expect(ask).toHaveBeenCalledTimes(2)
  })

  it('says while messages wait, so the page is not reloaded under them', () => {
    const g = createOutboxGuard(() => 0)
    expect(g.waiting()).toBe(false)
    g.report(1)
    expect(g.waiting()).toBe(true)
    g.report(0)
    expect(g.waiting()).toBe(false)
  })

  it("ignores a count that isn't a whole number", () => {
    const ask = vi.fn(() => 0)
    const g = createOutboxGuard(ask)
    for (const bad of [-1, 1.5, '3', null, 1e9]) g.report(bad)
    expect(g.mayLeave('quit')).toBe(true)
  })

  it('says close or quit, and one or several', () => {
    expect(outboxQuestion(1, 'close')).toMatchObject({ message: 'A message is still in the Outbox.', buttons: ['Cancel', 'Close anyway'] })
    expect(outboxQuestion(3, 'quit').message).toBe('3 messages are still in the Outbox.')
    expect(outboxQuestion(3, 'quit').detail).toContain("they won't be sent")
  })
})
