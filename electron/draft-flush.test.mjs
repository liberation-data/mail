import { describe, expect, it, vi } from 'vitest'
import flushing from './draft-flush.cjs'
const { createDraftFlush } = flushing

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
    const p = page(id => queueMicrotask(() => f.done(id)))
    await expect(f.flush(p)).resolves.toEqual({ answered: true, unsaved: [] })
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
      await expect(flushed).resolves.toEqual({ answered: false, unsaved: [] })
      expect(f.pending).toBe(0)
    } finally {
      vi.useRealTimers()
    }
  })

  it('goes on at once with no page, or a page that is gone', async () => {
    const f = createDraftFlush()
    const none = { answered: false, unsaved: [] }
    await expect(f.flush(null)).resolves.toEqual(none)
    await expect(f.flush({ isDestroyed: () => true, send() {} })).resolves.toEqual(none)
    await expect(f.flush({ isDestroyed: () => false, send() { throw new Error('gone') } })).resolves.toEqual(none)
  })

  it('takes only the answer to its own question', async () => {
    const f = createDraftFlush({ timeoutMs: 50 })
    const p = page(() => f.done(99))
    await expect(f.flush(p)).resolves.toEqual({ answered: false, unsaved: [] })
  })

  it('passes on the ids of drafts the service did not take, and nothing else the page says, for the log', async () => {
    const f = createDraftFlush()
    const p = page(id => queueMicrotask(() => f.done(id, ['d-0000000000000001', 'Dear Tess, the plan', 7, 'x'.repeat(65)])))
    await expect(f.flush(p)).resolves.toEqual({ answered: true, unsaved: ['d-0000000000000001'] })
  })

  it('goes on at once with a page that has died, and with one that dies while it is asked', async () => {
    const f = createDraftFlush({ timeoutMs: 60_000 })
    const none = { answered: false, unsaved: [] }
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
