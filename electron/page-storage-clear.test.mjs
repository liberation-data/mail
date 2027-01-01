import { afterEach, describe, expect, it, vi } from 'vitest'
import clearing from './page-storage-clear.cjs'
const { createPageStorageClearer } = clearing

/* The page's storage cleared for it to write anew (#814, #870), against a made-up Chromium. */
describe('clearing the page’s storage', () => {
  afterEach(() => vi.useRealTimers())
  const flush = () => new Promise(resolve => setImmediate(resolve))

  it('answers true once it is cleared, and tells nothing late', async () => {
    const clear = vi.fn(async () => {})
    const answers = []
    const late = vi.fn()
    createPageStorageClearer({ clear })(v => answers.push(v), late)
    await flush()
    expect(answers).toEqual([true])
    expect(clear).toHaveBeenCalledOnce()
    expect(late).not.toHaveBeenCalled()
  })

  it('answers false when it isn’t cleared in time, then tells the page once it is', async () => {
    vi.useFakeTimers()
    let done
    const clearer = createPageStorageClearer({ clear: () => new Promise(resolve => (done = resolve)), ms: 10000 })
    const answers = []
    const late = vi.fn()
    clearer(v => answers.push(v), late)
    await vi.advanceTimersByTimeAsync(10000)
    expect(answers).toEqual([false])
    done()
    await vi.advanceTimersByTimeAsync(0)
    expect(answers).toEqual([false])
    expect(late).toHaveBeenCalledOnce()
  })

  it('clears one at a time: one asked for while another is under way is answered false at once, and none starts', async () => {
    vi.useFakeTimers()
    let done
    const clear = vi.fn(() => new Promise(resolve => (done = resolve)))
    const clearer = createPageStorageClearer({ clear, ms: 10000 })
    const first = []
    const second = []
    const lateFirst = vi.fn()
    const lateSecond = vi.fn()
    clearer(v => first.push(v), lateFirst)
    await vi.advanceTimersByTimeAsync(10000)
    clearer(v => second.push(v), lateSecond)
    expect(second).toEqual([false])
    await vi.advanceTimersByTimeAsync(0)
    expect(clear).toHaveBeenCalledOnce()
    // The one under way ends: the page is told, and the next one asked for clears again.
    done()
    await vi.advanceTimersByTimeAsync(0)
    expect(lateFirst).toHaveBeenCalledOnce()
    expect(lateSecond).not.toHaveBeenCalled()
    const third = []
    clearer(v => third.push(v), vi.fn())
    await vi.advanceTimersByTimeAsync(0)
    done()
    await vi.advanceTimersByTimeAsync(0)
    expect(third).toEqual([true])
    expect(clear).toHaveBeenCalledTimes(2)
  })

  it('answers false when Chromium refuses, and clears again when next asked', async () => {
    const log = vi.fn()
    let refuse = true
    const clear = vi.fn(async () => {
      if (refuse) throw new Error('refused')
    })
    const clearer = createPageStorageClearer({ clear, log })
    const answers = []
    clearer(v => answers.push(v), vi.fn())
    await flush()
    refuse = false
    clearer(v => answers.push(v), vi.fn())
    await flush()
    expect(answers).toEqual([false, true])
    expect(log).toHaveBeenCalledWith('The page’s storage could not be cleared:', expect.any(Error))
  })
})
