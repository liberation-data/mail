// @vitest-environment happy-dom
import { act, cleanup, render } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { List, WIDTH, type Wheel, play, rowEl, shownX } from './swipeTesting'

/*
 * Issue #220: after a long swipe sends a message away, what is left of the same swipe must not move the message that
 * takes its place. Played here as the wheel events a page gets, with their times, from a model of each device:
 *
 * - Fingers start from rest, speed up over RAMP ms, move for a while and lift. On a Magic Mouse its driver (mousetouch)
 *   then glides on from the lift speed, slowing by 0.998 a ms (Apple's rate) until about 0.09 px/ms, up to two
 *   seconds, in 8 ms frames of whole hi-res steps; a new touch stops the glide at once. In "notches" mode it sends
 *   only whole notches (50 px), further apart as the glide slows (300 ms near its end).
 * - A laptop trackpad's fling slows much faster (0.99 a ms), and comes in big steps.
 * - The page gets one wheel event a frame (16 or, now and then, 33 ms; or 8.3 at 120 Hz), the device's steps since the last added
 *   together: a step's size follows the time since the one before. While the page is busy (the list redrawing as a
 *   row leaves) none come at all, and then one with all that was missed; or, `lost` (as recorded on a Magic Mouse), only
 *   a frame's worth, the rest gone. `jitter`: up to this many ms off each time.
 *
 * Positive dx is towards Trash (a row drawn to the left); the rows are 364 px wide, and the pointer stays where it
 * is, over whichever row is now first.
 */

// Hundreds of swipes replayed through real rows: a second or two alone, several times that on a busy machine.
const SLOW = { timeout: 30_000 }

/** Fingers down at `at`, up to `speed` px/ms (signed) over `ramp` ms, moving for `hold` ms more, then lifted. */
interface Touch {
  readonly at: number
  readonly speed: number
  readonly hold: number
  readonly ramp?: number
  /** Down as well, this much of the speed across: each axis glides on its own (mousetouch's are separate). */
  readonly down?: number
}
interface Device {
  /** The smallest step it sends, px. */
  readonly unit: number
  /** Its glide's slowing, per ms, and the speeds (px/ms) it needs at the lift, stops below and starts at most from. */
  readonly decay: number
  readonly start: number
  readonly stop: number
  readonly max: number
  /** How often it sends, ms. */
  readonly frame: number
}
const MOUSETOUCH: Device = { unit: 0.42, decay: 0.998, start: 0.73, stop: 0.09, max: 8.4, frame: 8 }
const NOTCHES: Device = { ...MOUSETOUCH, unit: 50 }
const LAPTOP: Device = { unit: 0.1, decay: 0.99, start: 0.5, stop: 0.2, max: 40, frame: 7 }
const RAMP = 80

/** A seeded random, so a sequence is the same each run. */
const random = (seed: number) => () => (seed = (seed * 1664525 + 1013904223) % 2 ** 32) / 2 ** 32

/**
 * The wheel events the page gets from these touches; `busy`: [from, ms] the page takes no events (`lost`: and what the
 * device sent meanwhile, all but its last frame, is gone); `frame`: the page's, ms.
 */
function wheel(touches: readonly Touch[], device: Device, { seed = 1, busy = [] as readonly (readonly [number, number])[], skip = 0.25, jitter = 0, frame = 16, lost = false } = {}): Wheel[] {
  const speed = (t: number, down: boolean) => {
    const touch = touches.findLast(o => o.at <= t)
    if (!touch) return 0
    const lift = touch.speed * (down ? (touch.down ?? 0) : 1)
    const ramp = touch.ramp ?? RAMP
    if (t < touch.at + ramp + touch.hold) return lift * Math.min(1, (t - touch.at) / ramp)
    if (Math.abs(lift) < device.start) return 0
    const v = Math.max(-device.max, Math.min(device.max, lift)) * device.decay ** (t - touch.at - ramp - touch.hold)
    return Math.abs(v) < device.stop ? 0 : v
  }
  const end = Math.max(...touches.map(o => o.at + (o.ramp ?? RAMP) + o.hold)) + 3000
  // The device's own steps.
  const sent: Wheel[] = []
  let acc = 0
  let accY = 0
  for (let f = device.frame; f <= end; f += device.frame) {
    for (let t = f - device.frame; t < f; t++) {
      if (touches.some(o => o.at === t)) acc = accY = 0
      acc += speed(t, false)
      accY += speed(t, true)
    }
    const step = Math.trunc(acc / device.unit) * device.unit
    const stepY = Math.trunc(accY / device.unit) * device.unit
    if (step || stepY) sent.push({ t: f, dx: step, dy: stepY })
    acc -= step
    accY -= stepY
  }
  // The page's, a frame at a time.
  const next = random(seed)
  const got: Wheel[] = []
  let i = 0
  for (let at = 0; at <= end; ) {
    let dx = 0
    let dy = 0
    let t = -1
    for (; i < sent.length && sent[i]!.t <= at; i++) {
      dx += sent[i]!.dx
      dy += sent[i]!.dy ?? 0
      t = sent[i]!.t
    }
    if (t >= 0) got.push({ t: Math.max(t - jitter * next(), (got.at(-1)?.t ?? -1) + 1), dx: Math.round(dx * 100) / 100, dy: Math.round(dy * 100) / 100 })
    at += next() < skip ? 2 * frame + 1 : frame
    const stall = busy.find(([from, ms]) => at > from && at < from + ms)
    if (stall) at = stall[0] + stall[1]
    if (stall && lost) while (i < sent.length && sent[i]!.t <= at - frame) i++
  }
  return got
}

/** The time of the first event, at or after `from`, by which row `id` has been drawn away from rest. */
function firstMove(events: readonly Wheel[], id: string, from: number, opts: Parameters<typeof play>[1] = {}) {
  let found = Infinity
  for (const e of events.filter(o => o.t >= from)) {
    cleanup()
    const ran = play(events.filter(o => o.t <= e.t), opts)
    if (ran.moved[id]! > 0) {
      found = e.t
      break
    }
  }
  cleanup()
  return found
}

/** One of the fuzzed glides: a swipe on any device, one to three stalls after; what it did besides Trash a. */
function glideCase(seed: number, frame = 16) {
  const next = random(seed * 15485863)
  const device = seed % 3 === 0 ? NOTCHES : seed % 5 === 0 ? LAPTOP : MOUSETOUCH
  const k = device === LAPTOP ? 5 : 1
  const ramp = 30 + 120 * next()
  const first: Touch = { at: 0, speed: k * (1.5 + 6 * next()), hold: 250 + 400 * next(), ramp }
  // One to three stalls, from just after the lift.
  const busy: [number, number][] = []
  let at = ramp + first.hold + 30 * next()
  for (let i = 0, n = 1 + Math.floor(3 * next()); i < n; i++) {
    at += 50 + 400 * next()
    const ms = 100 + 700 * next()
    busy.push([at, ms])
    at += ms
  }
  const ran = play(wheel([first], device, { seed, busy, skip: 0.5 * next(), jitter: 4 * next(), frame }))
  cleanup()
  return { seed, done: ran.done.filter(d => d !== 'Trash a'), b: ran.moved.b, c: ran.moved.c }
}

/** One of the fuzzed second swipes, 0.4 to 1.6 s after a first: whether it moved b, or null where it can't count. */
function secondCase(seed: number, frame = 16) {
  const next = random(seed * 104729)
  const device = seed % 3 === 0 ? NOTCHES : seed % 5 === 0 ? LAPTOP : MOUSETOUCH
  const k = device === LAPTOP ? 5 : 1
  const ramp = 30 + 120 * next()
  const first: Touch = { at: 0, speed: k * (1.5 + 5 * next()), hold: 300 + 300 * next(), ramp }
  const lift = ramp + first.hold
  const stall: [number, number] = [lift + 50 + 300 * next(), next() < 0.3 ? 0 : 200 + 600 * next()]
  const second: Touch = { at: Math.round(lift + 400 + 1200 * next()), speed: k * (0.8 + 2.5 * next()), hold: 60 + 400 * next(), ramp: 30 + 120 * next() }
  // Only where the first was sent away before the second began, and the page saw it begin (no stall over it).
  if (stall[0] + stall[1] > second.at - 50) return null
  const events = wheel([first, second], device, { seed, busy: [stall], frame })
  const before = play(events.filter(e => e.t < second.at))
  cleanup()
  if (before.when[0] === undefined || before.when[0] > second.at) return null
  const ran = play(events)
  cleanup()
  return { seed, a: ran.done[0], b: ran.moved.b! > 0 }
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame', 'performance', 'Date'] })
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(() => ({ top: 0, bottom: 80, height: 80, width: WIDTH, left: 0, right: WIDTH, x: 0, y: 0, toJSON: () => ({}) }))
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }))
  HTMLElement.prototype.setPointerCapture = () => {}
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
  delete (HTMLElement.prototype as { setPointerCapture?: unknown }).setPointerCapture
})

// A full swipe on a Magic Mouse: up to 2 px/ms, for 400 ms, then lifted, and the driver's glide.
const FULL: Touch = { at: 0, speed: 2, hold: 400 }
const LIFT = RAMP + FULL.hold

describe('what is left of a swipe that sent its row away moves no other row (#220)', () => {
  it('a Magic Mouse glide that stalls past 350 ms after the commit (the list busy as the row leaves)', () => {
    const events = wheel([FULL], MOUSETOUCH, { busy: [[LIFT + 150, 600]] })
    const ran = play(events)
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.moved).toMatchObject({ b: 0, c: 0 })
  })

  it('a big Magic Mouse swipe: its glide never sends the next message away too (as reported in #220)', () => {
    const big: Touch = { at: 0, speed: 6, hold: 400 }
    const ran = play(wheel([big], MOUSETOUCH, { busy: [[LIFT + 60, 380]] }))
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.moved).toMatchObject({ b: 0, c: 0 })
  })

  it('the commit at the wheel’s end: a stall of 400 ms is only 280 ms after the commit', () => {
    const events = wheel([FULL], MOUSETOUCH, { busy: [[LIFT + 150, 400]] })
    const ran = play(events)
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.moved).toMatchObject({ b: 0, c: 0 })
  })

  it('a glide in whole notches, its steps further apart as it slows', () => {
    const events = wheel([{ at: 0, speed: 3, hold: 400 }], NOTCHES, { busy: [[LIFT + 150, 400]] })
    expect(Math.max(...events.slice(1).map((e, i) => e.t - events[i]!.t))).toBeGreaterThan(250)
    const ran = play(events)
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.moved).toMatchObject({ b: 0, c: 0 })
  })

  it('a swipe that drifts down a little: its glide goes down too, in whole notches now and then a frame down only', SLOW, () => {
    // mousetouch glides each axis on its own, so a step down is no sign of a new gesture.
    let committed = 0
    for (let seed = 1; seed <= 150; seed++) {
      const next = random(seed * 7919)
      const device = seed % 2 ? NOTCHES : MOUSETOUCH
      const ramp = 30 + 120 * next()
      const first: Touch = { at: 0, speed: 1.5 + 6 * next(), hold: 250 + 400 * next(), ramp, down: 0.4 * next() }
      const busy: [number, number][] = []
      let at = ramp + first.hold + 30 * next()
      for (let i = 0, n = 1 + Math.floor(3 * next()); i < n; i++) {
        at += 50 + 400 * next()
        const ms = 100 + 700 * next()
        busy.push([at, ms])
        at += ms
      }
      const ran = play(wheel([first], device, { seed, busy, skip: 0.5 * next(), jitter: 4 * next() }))
      cleanup()
      // A swipe this far down may read as a scroll; those that sent a away are what count.
      if (ran.done[0] !== 'Trash a') continue
      committed++
      expect({ seed, done: ran.done, b: ran.moved.b, c: ran.moved.c }).toEqual({ seed, done: ['Trash a'], b: 0, c: 0 })
    }
    expect(committed).toBeGreaterThan(120)
  })

  it('on a 120 Hz display, where the page gets a step or two of the driver’s a frame', SLOW, () => {
    let committed = 0
    for (let seed = 1; seed <= 60; seed++) {
      const next = random(seed * 31337)
      const device = seed % 3 === 0 ? NOTCHES : MOUSETOUCH
      const ramp = 30 + 120 * next()
      const first: Touch = { at: 0, speed: 1.5 + 6 * next(), hold: 250 + 400 * next(), ramp }
      const busy: [number, number][] = [[ramp + first.hold + 50 + 400 * next(), 100 + 600 * next()]]
      const ran = play(wheel([first], device, { seed, busy, skip: 0.1 * next(), jitter: next(), frame: 25 / 3 }))
      cleanup()
      if (ran.done[0] === 'Trash a') committed++
      expect({ seed, done: ran.done, b: ran.moved.b, c: ran.moved.c }).toEqual({ seed, done: ['Trash a'], b: 0, c: 0 })
    }
    expect(committed).toBe(60)
  })

  it('a glide that comes back from a stall, short or long, with only a frame’s travel, at 60 and 120 Hz', SLOW, () => {
    // As recorded on a Magic Mouse (src/fixtures/swipe-capture-3.jsonl): 52 ms without a step, after 8 ms frames, then
    // the glide on at the speed it had. Taken over the gap, its first step back read as the glide all but stopped.
    // (Smooth glides, as recorded: one in whole notches back with a notch can't be told from a slow swipe's fingers.)
    let committed = 0
    for (let seed = 1; seed <= 120; seed++) {
      const next = random(seed * 7841)
      const device = MOUSETOUCH
      const ramp = 30 + 120 * next()
      const first: Touch = { at: 0, speed: 1.5 + 6 * next(), hold: 250 + 400 * next(), ramp }
      const busy: [number, number][] = []
      let at = ramp + first.hold + 30 * next()
      for (let i = 0, n = 1 + Math.floor(3 * next()); i < n; i++) {
        at += 20 + 300 * next()
        const ms = next() < 0.6 ? 25 + 60 * next() : 100 + 600 * next()
        busy.push([at, ms])
        at += ms
      }
      const frame = seed % 2 ? 25 / 3 : 16
      const ran = play(wheel([first], device, { seed, busy, skip: 0.1 * next(), jitter: next(), frame, lost: true }))
      cleanup()
      if (ran.done[0] === 'Trash a') committed++
      expect({ seed, done: ran.done, b: ran.moved.b, c: ran.moved.c }).toEqual({ seed, done: ['Trash a'], b: 0, c: 0 })
    }
    expect(committed).toBe(120)
  })

  it('slowing notches let the row go as a glide does, unless the mouse’s glide is known to be smooth and the gesture is in notches', () => {
    const events = (sizes: readonly number[]) => sizes.map((dx, i) => ({ t: i * 16, dx }))
    const push = Array<number>(12).fill(240)
    // No smooth glide seen yet (nothing above comes in 48 px notches): the last notch here ends a glide, so nothing
    // after it moves the row.
    expect(play(events([48, 48, 48, 240, 192, 144, 96, 48, ...push])).done).toEqual([])
    cleanup()
    // A Magic Mouse's smooth glide, then a device that isn't in notches, its glide passing through 48 px.
    play(events([48, 96, 192, 75, 132, 128, 126, 121, 117]))
    cleanup()
    expect(play(events([100, 200, 40, 80, 70, 60, 54, 48, ...push])).done).toEqual([])
  })

  it('a laptop trackpad’s fling, with the list busy as the row leaves', () => {
    const events = wheel([{ at: 0, speed: 12, hold: 120 }], LAPTOP, { busy: [[RAMP + 120 + 20, 360]], skip: 0 })
    const ran = play(events)
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.moved).toMatchObject({ b: 0, c: 0 })
  })

  it('the next row open when it slides in is neither pushed on nor sent away', () => {
    // A short swipe leaves b's button open; then a full one on a, the pointer moved back over it.
    const open: Touch = { at: 0, speed: 0.6, hold: 120 }
    const full = { ...FULL, at: 1500 }
    const events = wheel([open, full], MOUSETOUCH, { busy: [[full.at + LIFT + 150, 600]] })
    const ran = play(events, { on: e => (e.t < 1500 ? 'b' : undefined), from: 1500 })
    expect(ran.done).toEqual(['Trash a'])
    expect(rowEl('b')!.dataset.phase).toBe('open')
    expect(ran.moved.b).toBeLessThan(84 + 12)
    expect(ran.moved.c).toBe(0)
  })

  it('a row back under the same key, as a new row, is not taken by the glide', () => {
    const events = wheel([FULL], MOUSETOUCH, { busy: [[LIFT + 150, 600]] })
    let once = true
    // Watched from the end of the stall, by when a is back, a new row in the same place.
    const ran = play(events, { back: () => once && !(once = false), from: LIFT + 150 + 600 })
    expect(ran.done).toEqual(['Trash a'])
    expect(rowEl('a')).not.toBeNull()
    expect(ran.moved).toMatchObject({ a: 0, b: 0, c: 0 })
  })

  it('never moves another row, whatever the swipe, the device, the stalls and the timing', SLOW, () => {
    for (let seed = 1; seed <= 120; seed++) expect(glideCase(seed)).toEqual({ seed, done: [], b: 0, c: 0 })
  })

  // At 30 Hz a frame skipped is 67 ms, plus the device's own frame: steps 70 ms apart and more, though nothing stalled
  // (SMOOTH_GAP_MS). At 120 Hz the page gets a device step or two a frame.
  it('...nor on a 30 Hz screen, nor at 120 Hz', SLOW, () => {
    for (const frame of [100 / 3, 25 / 3]) for (let seed = 1; seed <= 120; seed++) expect({ frame, ...glideCase(seed, frame) }).toEqual({ frame, seed, done: [], b: 0, c: 0 })
  })

  it('...nor in the glides that did at RISE 1.3, from a longer run of the same', () => {
    expect(glideCase(528)).toEqual({ seed: 528, done: [], b: 0, c: 0 })
  })

})

describe('a swipe meant soon after is a swipe', () => {
  it('on a Magic Mouse, a second full swipe a second after the first lifted (its glide still going) sends the next row away', () => {
    const second: Touch = { at: LIFT + 1000, speed: 2, hold: 400 }
    const events = wheel([FULL, second], MOUSETOUCH, { busy: [[LIFT + 150, 400]] })
    expect(play(events).done).toEqual(['Trash a', 'Trash b'])
    cleanup()
    // It moves almost at once: within the first few steps, while the fingers are still speeding up.
    expect(firstMove(events, 'b', second.at)).toBeLessThanOrEqual(second.at + RAMP)
  })

  it('on a 120 Hz display, a second swipe a second after the first', () => {
    const second: Touch = { at: LIFT + 1000, speed: 2, hold: 400 }
    const events = wheel([FULL, second], MOUSETOUCH, { busy: [[LIFT + 150, 400]], skip: 0, frame: 25 / 3 })
    expect(play(events).done).toEqual(['Trash a', 'Trash b'])
    cleanup()
    expect(firstMove(events, 'b', second.at)).toBeLessThanOrEqual(second.at + RAMP)
  })

  // The first's glide is let go, and its row sent away, about 40 ms after the lift (LIFT), so a second begun 190 ms after
  // the lift begins 150 ms after the commit (swipe.tsx, REACT_MS): as soon as a person can see the row go.
  it('a second swipe begun as soon as the row sent away can be seen to go (a fast one, on a Mac trackpad too) sends the next away', () => {
    // A Mac trackpad's momentum slows at the rate mousetouch's does. Before, a new swipe recognised while the row was
    // still leaving took the leaving row, and all of it was lost (#220).
    for (let gap = 190; gap <= 300; gap += 10) {
      const second: Touch = { at: LIFT + gap, speed: 2, hold: 400 }
      expect({ gap, done: play(wheel([FULL, second], MOUSETOUCH, { skip: 0 })).done }).toEqual({ gap, done: ['Trash a', 'Trash b'] })
      cleanup()
    }
  })

  it('...but one begun before (the same push, the fingers lifted and back at once) moves no other row (#497)', () => {
    // As recorded on a busy machine (capture 55, swipeReplay.dom.test.tsx): the row barely moved, so the fingers swiped
    // again at once, and the commit came as they did.
    for (let gap = 70; gap <= 180; gap += 10) {
      const second: Touch = { at: LIFT + gap, speed: 2, hold: 400 }
      const ran = play(wheel([FULL, second], MOUSETOUCH, { skip: 0 }))
      expect({ gap, done: ran.done, b: ran.moved.b }).toEqual({ gap, done: ['Trash a'], b: 0 })
      cleanup()
    }
  })

  it('a second swipe begun once the first’s row could be seen to stay (a Trash that failed, a Flag) swipes it again; one begun before doesn’t', () => {
    // The glide that sent it was let go a step before: what was left of it must not swallow the new swipe.
    for (let gap = 70; gap <= 300; gap += 10) {
      const second: Touch = { at: LIFT + gap, speed: 2, hold: 400 }
      const twice = gap >= 190
      expect({ gap, done: play(wheel([FULL, second], MOUSETOUCH, { skip: 0 }), { stays: true }).done }).toEqual({ gap, done: twice ? ['Trash a', 'Trash a'] : ['Trash a'] })
      cleanup()
      const flags = [{ ...FULL, speed: -2 }, { ...second, speed: -2 }]
      expect({ gap, done: play(wheel(flags, MOUSETOUCH, { skip: 0 })).done }).toEqual({ gap, done: twice ? ['Flag a', 'Flag a'] : ['Flag a'] })
      cleanup()
    }
  })

  it('a short second swipe opens the next row’s button', () => {
    const second: Touch = { at: LIFT + 900, speed: 1, hold: 60 }
    const ran = play(wheel([FULL, second], MOUSETOUCH, { busy: [[LIFT + 150, 400]] }))
    expect(ran.done).toEqual(['Trash a'])
    expect(document.querySelector<HTMLElement>('[data-id="b"] .swipe')!.dataset.phase).toBe('open')
  })

  it('a swipe the other way, to Flag, soon after', () => {
    const second: Touch = { at: LIFT + 700, speed: -1.5, hold: 400 }
    const ran = play(wheel([FULL, second], MOUSETOUCH, { busy: [[LIFT + 150, 400]] }))
    expect(ran.done).toEqual(['Trash a', 'Flag b'])
  })

  it('a swipe once the glide is over, as before', () => {
    const second: Touch = { at: LIFT + 3500, speed: 2, hold: 400 }
    const events = wheel([FULL, second], MOUSETOUCH)
    expect(play(events).done).toEqual(['Trash a', 'Trash b'])
    cleanup()
    expect(firstMove(events, 'b', second.at)).toBeLessThanOrEqual(second.at + RAMP)
  })

  it('a laptop trackpad’s second flick, 1.0 s after the first', () => {
    // Its glide runs 0.4 s and the commit comes at the wheel's end: nothing starts again within 400 ms of that (FLOOR_MS,
    // #506). At 0.7 s, 170 ms after the commit, b still went, a quarter of a second late; no recording has one that soon.
    const first: Touch = { at: 0, speed: 12, hold: 120 }
    const second: Touch = { at: RAMP + 120 + 1000, speed: 12, hold: 120 }
    const events = wheel([first, second], LAPTOP, { skip: 0 })
    expect(play(events).done).toEqual(['Trash a', 'Trash b'])
    cleanup()
    expect(firstMove(events, 'b', second.at)).toBeLessThanOrEqual(second.at + RAMP)
  })

  it('a scroll straight after still scrolls the list', () => {
    const events: Wheel[] = [...wheel([FULL], MOUSETOUCH).filter(e => e.t < LIFT + 300), ...Array.from({ length: 10 }, (_, i) => ({ t: LIFT + 320 + 16 * i, dx: 0, dy: 30 }))]
    const ran = play(events)
    expect(ran.done).toEqual(['Trash a'])
    expect(ran.scrollsTaken).toBe(0)
  })

  it('a second swipe from 0.4 to 1.6 s after the first is never dead', SLOW, () => {
    let tried = 0
    for (let seed = 1; seed <= 60; seed++) {
      const ran = secondCase(seed)
      if (!ran) continue
      tried++
      expect(ran).toEqual({ seed, a: 'Trash a', b: true })
    }
    expect(tried).toBeGreaterThan(30)
  })

  // Every 30 Hz frame read as a stall (SMOOTH_GAP_MS under 34 ms), the floor is never measured and some stay dead.
  it('...nor on a 30 Hz screen, nor at 120 Hz', SLOW, () => {
    for (const frame of [100 / 3, 25 / 3]) {
      let tried = 0
      for (let seed = 1; seed <= 60; seed++) {
        const ran = secondCase(seed, frame)
        if (!ran) continue
        tried++
        expect({ frame, ...ran }).toEqual({ frame, seed, a: 'Trash a', b: true })
      }
      expect(tried).toBeGreaterThan(30)
    }
  })

  it('...nor the ones that were at RISE 2, from a longer run of the same', () => {
    expect(secondCase(126)).toEqual({ seed: 126, a: 'Trash a', b: true })
  })


  it('touch: the next row swipes at once after a touch swipe sent one away', () => {
    render(<List ids={['a', 'b', 'c']} done={[]} />)
    const drag = (id: string, xs: number[]) => {
      const el = rowEl(id)!
      el.dispatchEvent(new PointerEvent('pointerdown', { pointerType: 'touch', pointerId: 1, clientX: 370, clientY: 40, bubbles: true }))
      for (const x of xs) el.dispatchEvent(new PointerEvent('pointermove', { pointerType: 'touch', pointerId: 1, clientX: x, clientY: 40, bubbles: true }))
      el.dispatchEvent(new PointerEvent('pointerup', { pointerType: 'touch', pointerId: 1, clientX: xs.at(-1), clientY: 40, bubbles: true }))
    }
    act(() => drag('a', [300, 200, 100, -400]))
    act(() => vi.advanceTimersByTime(400))
    expect(rowEl('a')).toBeNull()
    act(() => drag('b', [340, 300]))
    expect(shownX(rowEl('b')!)).toBeLessThan(0)
  })
})


