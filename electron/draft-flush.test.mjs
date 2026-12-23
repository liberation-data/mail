import { describe, expect, it, vi } from 'vitest'
import flushing from './draft-flush.cjs'
const { composeWindows, createDraftFlush, quitLine } = flushing

/** A page that answers each flush as `answer` says: at once, later, or never. */
function page(answer) {
  const sent = []
  return {
    sent,
    isDestroyed: () => false,
    send(channel, id) {
      sent.push([channel, id])
      answer?.(id)
    },
  }
}

describe('saving drafts before closing or quitting', () => {
  it('waits for the page to say its drafts are saved', async () => {
    const f = createDraftFlush()
    const p = page(id => queueMicrotask(() => f.done(id, [], 0)))
    await expect(f.flush(p)).resolves.toEqual({ answered: true, unsaved: [], saved: 0 })
    expect(p.sent).toEqual([['mail:flush-drafts', 1]])
    expect(f.pending).toBe(0)
  })

  it('waits no longer than its bound for a page that never answers', async () => {
    vi.useFakeTimers()
    try {
      const f = createDraftFlush({ timeoutMs: 3000 })
      const flushed = f.flush(page())
      vi.advanceTimersByTime(2999)
      expect(f.pending).toBe(1)
      vi.advanceTimersByTime(1)
      await expect(flushed).resolves.toEqual({ answered: false, unsaved: [], saved: 0 })
      expect(f.pending).toBe(0)
    } finally {
      vi.useRealTimers()
    }
  })

  it('goes on at once with no page, or a page that is gone', async () => {
    const f = createDraftFlush()
    const none = { answered: false, unsaved: [], saved: 0 }
    await expect(f.flush(null)).resolves.toEqual(none)
    await expect(f.flush({ isDestroyed: () => true, send() {} })).resolves.toEqual(none)
    await expect(f.flush({ isDestroyed: () => false, send() { throw new Error('gone') } })).resolves.toEqual(none)
  })

  it('takes only the answer to its own question', async () => {
    const f = createDraftFlush({ timeoutMs: 50 })
    const p = page(() => f.done(99))
    await expect(f.flush(p)).resolves.toEqual({ answered: false, unsaved: [], saved: 0 })
  })

  it('passes on the ids of drafts the service did not take, and nothing else the page says, for the log', async () => {
    const f = createDraftFlush()
    const p = page(id => queueMicrotask(() => f.done(id, ['d-0000000000000001', 'Dear Tess, the plan', 7, 'x'.repeat(65)], 1)))
    await expect(f.flush(p)).resolves.toEqual({ answered: true, unsaved: ['d-0000000000000001'], saved: 1 })
  })

  it('goes on at once with a page that has died, and with one that dies while it is asked', async () => {
    const f = createDraftFlush({ timeoutMs: 60_000 })
    const none = { answered: false, unsaved: [], saved: 0 }
    const send = vi.fn()
    await expect(f.flush({ isDestroyed: () => false, isCrashed: () => true, send })).resolves.toEqual(none)
    expect(send).not.toHaveBeenCalled()
    const closing = f.flush({ isDestroyed: () => false, isCrashed: () => false, send })
    const quitting = f.flush({ isDestroyed: () => false, isCrashed: () => false, send })
    f.gone()
    await expect(Promise.all([closing, quitting])).resolves.toEqual([none, none])
    expect(f.pending).toBe(0)
  })
})

describe('what the log says of drafts (#489)', () => {
  it('passes on how many drafts open in Compose the service has, a count and nothing else', async () => {
    const f = createDraftFlush()
    const answers = [2, 'Dear Tess', -1, 1.5, 1001, null]
    const p = page(id => queueMicrotask(() => f.done(id, ['d-0000000000000001'], answers.shift())))
    await expect(f.flush(p)).resolves.toEqual({ answered: true, unsaved: ['d-0000000000000001'], saved: 2 })
    // No count: the page couldn't save them (preload.cjs), so nothing is confirmed.
    for (let i = 0; i < 5; i++) await expect(f.flush(p)).resolves.toEqual({ answered: false, unsaved: [], saved: 0 })
  })

  it('logs one line as Compose windows open or close, with only how many', () => {
    const log = vi.fn()
    const windows = composeWindows({ log })
    expect(windows.open).toBe(0)
    windows.told(1)
    windows.told(2)
    windows.told(2)
    windows.told(1)
    windows.told(0)
    expect(log.mock.calls).toEqual([['Compose windows open: 1'], ['Compose windows open: 2'], ['Compose windows open: 1'], ['Compose windows open: 0']])
  })

  it('takes nothing but a count of windows from the page', () => {
    const log = vi.fn()
    const windows = composeWindows({ log })
    windows.told(3)
    for (const said of ['Re: the plan', 'tess@example.com', -1, 2.5, 1001, null, undefined, { length: 2 }]) windows.told(said)
    expect(log.mock.calls).toEqual([['Compose windows open: 3']])
    expect(windows.open).toBe(3)
  })

  it('forgets the Compose windows of a window closed once its page saved them, and keeps those of one that did not answer', () => {
    const log = vi.fn()
    const windows = composeWindows({ log })
    windows.told(2)
    // Linux: the last window closes, its page not answering, and Mail quits with no page left to ask.
    windows.closed(false)
    expect(quitLine({ answered: false, unsaved: [], saved: 0 }, windows.open)).toBe('Quitting: 0 drafts saved, 2 not answered')
    windows.closed(true)
    expect(windows.open).toBe(0)
    expect(log.mock.calls).toEqual([['Compose windows open: 2'], ['Compose windows open: 0']])
  })

  it('says at quit how many drafts were saved, and how many Compose windows had no answer', () => {
    expect(quitLine({ answered: true, unsaved: [], saved: 2 }, 2)).toBe('Quitting: 2 drafts saved, 0 not answered')
    // The page didn't answer: what was in its windows is only what was saved before.
    expect(quitLine({ answered: false, unsaved: [], saved: 0 }, 3)).toBe('Quitting: 0 drafts saved, 3 not answered')
    expect(quitLine({ answered: false, unsaved: [], saved: 0 }, 0)).toBe('Quitting: 0 drafts saved, 0 not answered')
  })
})
