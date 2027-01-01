import { describe, expect, it, vi } from 'vitest'
import { QUIET, route, slowWindow } from './slow-window.cjs'

const start = () => {
  const lines = []
  const clock = { at: 1_000_000 }
  return { lines, clock, slow: slowWindow({ log: line => lines.push(line), now: () => clock.at }) }
}

describe('slowWindow (#665)', () => {
  it('says a slow click, key or busy stretch in milliseconds, and nothing of a quick one', () => {
    const { lines, slow } = start()
    slow.told('click', 100, 200, 100)
    slow.told('click', 610.4, 150, 60)
    slow.told('key', 0, 700, 8)
    slow.told('busy', 0, 900, 0)
    expect(lines).toEqual([
      'Slow window: a click showed after 820 ms: 610 ms before Mail had it, 150 ms in its code, 60 ms to draw',
      'Slow window: a key showed after 708 ms: 0 ms before Mail had it, 700 ms in its code, 8 ms to draw',
      'Slow window: busy for 900 ms, answering nothing',
    ])
  })

  it('takes nothing but numbers and those three words from the page', () => {
    const { lines, slow } = start()
    for (const what of ['Re: the plan', '', null, undefined, {}]) slow.told(what, 0, 900, 0)
    for (const n of ['900', NaN, Infinity, -900, null, undefined, {}, 1e12]) slow.told('click', n, 900, 0)
    expect(lines).toEqual([])
  })

  it('says a slow request by its method and the code’s words, never an id or an address', () => {
    const { lines, slow } = start()
    slow.answered('POST', '/api/threads/change', 1240.3)
    slow.answered('GET', '/api/threads', 499)
    slow.answered('GET', '/api/threads/gmail:me@example.com:t:18f/bodies', 800)
    expect(lines).toEqual(['Slow window: POST threads/change was answered after 1240 ms', 'Slow window: GET threads/…/bodies was answered after 800 ms'])
    expect(route('/api/people')).toBe('people')
    expect(route('/api/pictures/abc')).toBe('pictures/…')
    expect(route('/api/drafts/0a1b/opened')).toBe('drafts/…/opened')
    expect(route('/api/drafts/0a1b/sent')).toBe('drafts/…/sent')
    expect(route('/api/summaries/again')).toBe('summaries/again')
  })

  it('leaves out what takes as long as it takes', () => {
    const { lines, slow } = start()
    for (const path of ['/api/events', '/api/send', '/api/outgoing', '/api/sync', '/api/keyring/unlock', '/api/keyring/remove', '/api/outgoing/f/thumb', '/api/outgoing/f/pages/2', '/api/attachments/a/thumb', '/api/threads/t/summary', '/api/accounts/imap', '/api/quiet-rules/suggest']) slow.answered('POST', path, 9000)
    expect(lines).toEqual([])
    slow.answered('GET', '/api/sync/status', 900)
    slow.answered('GET', '/api/accounts', 900)
    slow.answered('GET', '/api/outgoing/limit', 900)
    slow.answered('POST', '/api/quiet-rules/change', 900)
    expect(lines).toHaveLength(4)
  })

  it('says a request that failed had no answer, and nothing of one the computer slept through', () => {
    const { lines, slow } = start()
    slow.answered('GET', '/api/search', 60_004, false)
    slow.answered('GET', '/api/threads', 3_600_000)
    expect(lines).toEqual(['Slow window: GET search had no answer after 60004 ms'])
  })

  it('goes on saying a kind when the computer’s clock is set back', () => {
    vi.useFakeTimers({ now: 10_000_000, toFake: ['Date', 'performance'] })
    try {
      const lines = []
      const slow = slowWindow({ log: line => lines.push(line) })
      slow.answered('GET', '/api/threads', 600)
      vi.setSystemTime(10_000_000 - 3_600_000)
      vi.advanceTimersByTime(QUIET)
      slow.answered('GET', '/api/threads', 600)
      expect(lines).toHaveLength(2)
    } finally {
      vi.useRealTimers()
    }
  })

  it('says a kind once in a while, or at once when twice as slow, with how many went unsaid', () => {
    const { lines, clock, slow } = start()
    slow.answered('GET', '/api/threads', 600)
    slow.answered('GET', '/api/threads', 700)
    slow.answered('GET', '/api/search', 700)
    slow.answered('GET', '/api/threads', 1300)
    clock.at += QUIET
    slow.answered('GET', '/api/threads', 600)
    expect(lines).toEqual([
      'Slow window: GET threads was answered after 600 ms',
      'Slow window: GET search was answered after 700 ms',
      'Slow window: GET threads was answered after 1300 ms; 1 more since the last such line',
      'Slow window: GET threads was answered after 600 ms',
    ])
  })
})
