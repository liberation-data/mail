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
    await expect(f.flush(p)).resolves.toBe(true)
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
      await expect(flushed).resolves.toBe(false)
      expect(f.pending).toBe(0)
    } finally {
      vi.useRealTimers()
    }
  })

  it('goes on at once with no page, or a page that is gone', async () => {
    const f = createDraftFlush()
    await expect(f.flush(null)).resolves.toBe(false)
    await expect(f.flush({ isDestroyed: () => true, send() {} })).resolves.toBe(false)
    await expect(f.flush({ isDestroyed: () => false, send() { throw new Error('gone') } })).resolves.toBe(false)
  })

  it('takes only the answer to its own question', async () => {
    const f = createDraftFlush({ timeoutMs: 50 })
    const p = page(() => f.done(99))
    await expect(f.flush(p)).resolves.toBe(false)
  })
})
