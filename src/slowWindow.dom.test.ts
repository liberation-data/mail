// @vitest-environment happy-dom
import { afterEach, expect, it, vi } from 'vitest'
import { watchSlowWindow } from './slowWindow'

type Heard = (list: { getEntries: () => unknown[] }) => void
/** The browser's observer, by the type of entry each was asked for. */
const browser = (unknown: string[] = []) => {
  const heard = new Map<string, Heard>()
  const Observer = class {
    type = ''
    constructor(readonly on: Heard) {}
    observe({ type }: { type: string }) {
      if (unknown.includes(type)) throw new TypeError(type)
      heard.set((this.type = type), this.on)
    }
    disconnect() {
      heard.delete(this.type)
    }
  } as unknown as typeof PerformanceObserver
  return { heard, Observer, say: (type: string, ...entries: unknown[]) => heard.get(type)?.({ getEntries: () => entries }) }
}
const event = (name: string, interactionId: number, duration: number, waited = 0, worked = 0) => ({ name, interactionId, duration, startTime: 1000, processingStart: 1000 + waited, processingEnd: 1000 + waited + worked })

afterEach(() => vi.restoreAllMocks())

it('tells of a slow click once, with the work of all its events, and of a slow key (#665)', () => {
  const tell = vi.fn()
  const { Observer, say } = browser()
  watchSlowWindow(tell, Observer)
  say('event', event('pointerup', 7, 824, 610, 0), event('click', 7, 824, 612, 148), event('keydown', 8, 704, 0, 700), event('mouseover', 0, 900), event('click', 9, 96))
  expect(tell.mock.calls).toEqual([['click', 610, 150, 64], ['key', 0, 700, 4]])
})

it('adds up to the time till the slowest was drawn, not to what came after it, as a button held down and let go', () => {
  const tell = vi.fn()
  const { Observer, say } = browser()
  watchSlowWindow(tell, Observer)
  // Told together, as the browser holds the pointerdown's until the pointerup.
  say('event', event('pointerdown', 7, 800, 700, 50), { ...event('click', 7, 600, 0, 550), startTime: 6000, processingStart: 6000, processingEnd: 6550 })
  expect(tell.mock.calls).toEqual([['click', 700, 50, 50]])
})

it('calls typing through an input method a key, which comes as an input event', () => {
  const tell = vi.fn()
  const { Observer, say } = browser()
  watchSlowWindow(tell, Observer)
  say('event', event('input', 7, 704, 0, 700))
  expect(tell.mock.calls).toEqual([['key', 0, 700, 4]])
})

it('tells of a long busy stretch, not of a short one, and of nothing in a window not seen', () => {
  const tell = vi.fn()
  const { Observer, say } = browser()
  watchSlowWindow(tell, Observer)
  say('longtask', { duration: 90 }, { duration: 900 })
  expect(tell.mock.calls).toEqual([['busy', 0, 900, 0]])
  vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
  say('longtask', { duration: 900 })
  say('event', event('click', 7, 824))
  expect(tell).toHaveBeenCalledTimes(1)
})

it('watches nothing with no app to tell, goes on without a kind the browser lacks, and stops', () => {
  const { heard, Observer } = browser(['longtask'])
  watchSlowWindow(undefined, Observer)
  expect(heard.size).toBe(0)
  const stop = watchSlowWindow(vi.fn(), Observer)
  expect([...heard.keys()]).toEqual(['event'])
  stop()
  expect(heard.size).toBe(0)
})

it('leaves out what came of the same press before the slowest of its events', () => {
  const tell = vi.fn()
  const { Observer, say } = browser()
  watchSlowWindow(tell, Observer)
  // Pressed at 1000, let go at 1700: the second is the slowest, and waited 50 ms.
  say('event', event('pointerdown', 7, 600, 10, 580), { ...event('click', 7, 800), startTime: 1700, processingStart: 1750, processingEnd: 2450 })
  expect(tell.mock.calls).toEqual([['click', 50, 700, 50]])
})
