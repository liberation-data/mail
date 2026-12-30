// @vitest-environment happy-dom
import { readFileSync } from 'node:fs'
import { act, cleanup, render } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { SwipeRow, logSwipesTo } from './swipe'
import { WIDTH, type Wheel, freshTime, play, replay, rowEl, shownX, swipeRecords } from './swipeTesting'

/*
 * The swipe log (#220): with MAIL_SWIPE_LOG=1 the app records each wheel step a row gets, and what the swipe made of
 * it, so a real device's swipe can be played back here through real rows (`replay`) and become a test.
 */

/** A full swipe towards Trash: fingers speeding up to 2 px/ms over 80 ms, for 400 ms, a frame each 16 ms; then a glide. */
const SWIPE: Wheel[] = Array.from({ length: 30 }, (_, i) => ({ t: 16 * (i + 1), dx: i < 5 ? 6 * (i + 1) : 32 }))
const GLIDE: Wheel[] = Array.from({ length: 40 }, (_, i) => ({ t: 496 + 16 * (i + 1), dx: Math.max(2, Math.round(30 * 0.97 ** i)) }))

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame', 'performance', 'Date'] })
  vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(() => ({ top: 0, bottom: 80, height: 80, width: WIDTH, left: 0, right: WIDTH, x: 0, y: 0, toJSON: () => ({}) }))
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }))
})
afterEach(() => {
  logSwipesTo(null)
  cleanup()
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

describe('the swipe log', () => {
  it('writes nothing when off (the app not run with MAIL_SWIPE_LOG=1)', () => {
    const debug = vi.spyOn(console, 'debug')
    const log = vi.spyOn(console, 'log')
    expect(play([...SWIPE, ...GLIDE]).done).toEqual(['Trash a'])
    expect(debug).not.toHaveBeenCalled()
    expect(log).not.toHaveBeenCalled()
  })

  it('...nor once turned off again', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    logSwipesTo(null)
    play(SWIPE)
    expect(lines).toEqual([])
  })

  it('records each wheel step, what the swipe made of it, the commit and the swipe’s end; rows by number only', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    // Rows that show what a message would: none of it may reach the log.
    const rows = ['Lunch on Friday? from Ada Lovelace', 'Invoice 4471 from Grace Hopper']
    render(
      <div>
        {rows.map(text => (
          <div key={text} data-id={text}>
            <SwipeRow leading={{ label: 'Flag', icon: null, tone: 'flag', removes: false, run: () => {} }} trailing={{ label: 'Trash', icon: null, tone: 'bad', removes: true, run: () => {} }}>
              {text}
            </SwipeRow>
          </div>
        ))}
      </div>,
    )
    const [first] = document.querySelectorAll<HTMLElement>('.swipe')
    const base = freshTime()
    for (const e of [...SWIPE, ...GLIDE]) {
      act(() => vi.advanceTimersByTime(16))
      const ev = new WheelEvent('wheel', { deltaX: e.dx, deltaY: 0, bubbles: true, cancelable: true })
      Object.defineProperty(ev, 'timeStamp', { value: base + e.t })
      act(() => void first!.dispatchEvent(ev))
    }
    act(() => vi.advanceTimersByTime(3000))

    expect(lines.length).toBeGreaterThan(SWIPE.length)
    expect(lines.every(l => l.startsWith('swipe-log {'))).toBe(true)
    const text = lines.join('\n')
    for (const word of ['Lunch', 'Ada', 'Invoice', '4471', 'Grace', 'Trash', 'Flag']) expect(text).not.toContain(word)
    const records = swipeRecords(text)
    const wheel = records.filter(r => r.k === 'wheel')
    expect(wheel).toHaveLength(SWIPE.length + GLIDE.length)
    expect(Object.keys(wheel[0]!).sort()).toEqual(['again', 'axis', 'did', 'dx', 'dy', 'fingers', 'gestureRow', 'k', 'latched', 'mode', 'n', 'ownRow', 'pos', 'row', 'spent', 't', 'w', 'x'].sort())
    expect(wheel[0]).toMatchObject({ k: 'wheel', t: base + 16, dx: 6, dy: 0, mode: 0, row: 0, pos: 0, w: WIDTH, axis: null, did: 'undecided', spent: false })
    // The play before this one's swipe was spent; long after, a step starts a new one.
    expect(wheel[0]!.again).toEqual({ starts: true, why: 'timed out' })
    expect(wheel[1]).toMatchObject({ axis: 'x', gestureRow: 0, ownRow: true, did: 'moves' })
    expect(wheel.find(r => (r.x as number) < 0)).toBeDefined()
    // The commit, its way (a row drawn left is Trash's) and that it was by the wheel.
    expect(records.filter(r => r.k === 'commit')).toEqual([expect.objectContaining({ row: 0, dir: -1, action: 'removes', byWheel: true, ignored: false })])
    // What is left of the swipe after the commit is spent (each step records the state it leaves), and each step says
    // why it does or doesn't start a new one.
    const after = records.slice(records.findIndex(r => r.k === 'commit') + 1).filter(r => r.k === 'wheel' && r.did !== 'glide: let go')
    expect(after.length).toBeGreaterThan(0)
    expect(after.every(r => r.spent === true && r.did === 'spent')).toBe(true)
    expect(after.every(r => typeof (r.again as { why?: unknown }).why === 'string' && (r.again as { starts: boolean }).starts === false)).toBe(true)
  })

  it('changes nothing it records: the same streams give the same outcomes, times and movement, on or off', async () => {
    const second = SWIPE.map(e => ({ ...e, t: e.t + 3000 }))
    const streams: Array<[Wheel[], Parameters<typeof play>[1]?]> = [
      [[...SWIPE, ...GLIDE, ...second]],
      [SWIPE, { on: e => (e.t > 200 ? 'b' : undefined) }],
      [SWIPE.map(e => ({ ...e, dy: 40 }))],
      [[...SWIPE, ...GLIDE], { stays: true }],
      [[...SWIPE, ...GLIDE], { back: () => true }],
    ]
    // The page's gesture is module state and the fake clock runs on from one play to the next: each run gets both afresh.
    const run = async (events: Wheel[], options: Parameters<typeof play>[1], on: boolean) => {
      vi.resetModules()
      vi.useRealTimers()
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame', 'performance', 'Date'] })
      const swipe = await import('./swipe')
      const testing = await import('./swipeTesting')
      const lines: string[] = []
      swipe.logSwipesTo(on ? line => lines.push(line) : null)
      const ran = testing.play(events, options)
      cleanup()
      return { ran, lines }
    }
    for (const [events, options] of streams) {
      const off = await run(events, options, false)
      const on = await run(events, options, true)
      
      expect(on.lines.length).toBeGreaterThan(0)
      expect(off.lines).toEqual([])
      expect(on.ran).toEqual(off.ran)
    }
  })

  it('a row under the pointer that is not the gesture’s own says so', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    // The swipe begins over a and goes on over b (the pointer moved, or b slid up under it).
    play(SWIPE, { on: e => (e.t > 200 ? 'b' : undefined) })
    const moved = swipeRecords(lines.join('\n')).filter(r => r.k === 'wheel' && r.row === 1)
    expect(moved.length).toBeGreaterThan(0)
    expect(moved.every(r => r.ownRow === false && r.gestureRow === 0 && r.did === "another row's")).toBe(true)
  })
})

/*
 * The wheel's end goes by the wheel's clock (e.timeStamp), not by when a timer ran (#497): on a busy page a wheel event
 * waits for a frame while timers don't, so the end's timer ran with the next step still waiting (capture 55: the end at
 * 1167074 on the page's clock, then a step stamped 1166953.9), and let the swipe go under moving fingers.
 */
describe('the wheel’s end, by the wheel’s clock (#497)', () => {
  const rows = () =>
    render(
      <div>
        {['a', 'b'].map(id => (
          <div key={id} data-id={id}>
            <SwipeRow leading={{ label: 'Flag', icon: null, tone: 'flag', removes: false, run: () => {} }} trailing={{ label: 'Trash', icon: null, tone: 'bad', removes: true, run: () => {} }}>
              {id}
            </SwipeRow>
          </div>
        ))}
      </div>,
    )
  /** Sends a wheel step to the first row, stamped `t` after `base`, without running any timer. */
  const send = (base: number, t: number, dx: number) => {
    const ev = new WheelEvent('wheel', { deltaX: dx, deltaY: 0, bubbles: true, cancelable: true })
    Object.defineProperty(ev, 'timeStamp', { value: base + t })
    act(() => void document.querySelector('.swipe')!.dispatchEvent(ev))
  }
  const kinds = (lines: string[]) => swipeRecords(lines.join('\n')).filter(r => r.k !== 'wheel' || r.did !== 'moves').map(r => (r.k === 'wheel' ? `${r.k} ${r.did}` : r.k))

  it('a step that came in time, though the page handles it after the end’s timer ran, goes on with the swipe', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    rows()
    const base = freshTime()
    for (const e of SWIPE.slice(0, 10)) {
      act(() => vi.advanceTimersByTime(16))
      send(base, e.t, e.dx)
    }
    // The page busy until the end's timer has run, the next step (16 ms after the last) still waiting for a frame.
    act(() => vi.advanceTimersByTime(121))
    send(base, SWIPE[9]!.t + 16, 32)
    expect(kinds(lines)).toEqual(['wheel undecided'])
    act(() => vi.advanceTimersByTime(3000))
    expect(kinds(lines)).toEqual(['wheel undecided', 'end'])
  })

  it('a step that comes long after the last, before the end’s timer could run, ends the swipe first', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    rows()
    const base = freshTime()
    for (const e of SWIPE) {
      act(() => vi.advanceTimersByTime(16))
      send(base, e.t, e.dx)
    }
    // The page busy from the last step on: no timer ran, and the next step is stamped 300 ms after the last.
    send(base, SWIPE.at(-1)!.t + 300, 6)
    expect(kinds(lines).slice(1)).toEqual(['end', 'commit', 'wheel spent'])
  })

  it('a short swipe on a page that draws few frames opens its button, as on one that draws all of them', () => {
    // Five frames a second: the row is drawn only a little of the way the fingers went when the wheel ends.
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => window.setTimeout(() => cb(performance.now()), 200))
    vi.stubGlobal('cancelAnimationFrame', (id: number) => window.clearTimeout(id))
    rows()
    const base = freshTime()
    for (let i = 1; i <= 4; i++) {
      act(() => vi.advanceTimersByTime(16))
      send(base, 16 * i, 20)
    }
    act(() => vi.advanceTimersByTime(3000))
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('open')
  })

  it('a swipe in a window that draws no frames (hidden, minimised) still ends', () => {
    vi.stubGlobal('requestAnimationFrame', () => 1)
    vi.stubGlobal('cancelAnimationFrame', () => {})
    rows()
    const base = freshTime()
    for (let i = 1; i <= 4; i++) {
      act(() => vi.advanceTimersByTime(16))
      send(base, 16 * i, 20)
    }
    act(() => vi.advanceTimersByTime(3000))
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).not.toBe('moving')
  })
})

/*
 * The row's width is read as it starts to move and on a resize, never each frame (#506): read after a frame's writes,
 * it had the browser lay the page out in the middle of the script.
 */
describe('the row’s width (#506)', () => {
  const reads = () => vi.mocked(HTMLElement.prototype.getBoundingClientRect).mock.calls.length

  it('is read once a swipe, not each frame', () => {
    const before = reads()
    const second = SWIPE.map(e => ({ ...e, t: e.t + 3000 }))
    expect(play([...SWIPE, ...GLIDE, ...second]).done).toEqual(['Trash a', 'Trash b'])
    expect(reads() - before).toBe(2)
  })

  it('a resize mid-swipe counts at once: a swipe that latches only at the new width sends the row away', () => {
    const observers: { cb: ResizeObserverCallback; el?: Element }[] = []
    vi.stubGlobal(
      'ResizeObserver',
      class {
        o: { cb: ResizeObserverCallback; el?: Element }
        constructor(cb: ResizeObserverCallback) {
          observers.push((this.o = { cb }))
        }
        observe(el: Element) {
          this.o.el = el
        }
        unobserve() {}
        disconnect() {}
      },
    )
    const steady = Array.from({ length: 28 }, (_, i) => ({ t: 16 * (i + 1), dx: 20 }))
    const resized = (w: number) => {
      const el = document.querySelector('.swipe')!
      for (const o of observers.filter(o => o.el === el)) o.cb([{ target: el, borderBoxSize: [{ inlineSize: w, blockSize: 80 }], contentRect: { width: w } } as unknown as ResizeObserverEntry], {} as ResizeObserver)
    }
    // 560 px of travel draws the row 210 px across: short of the latch on a 364 px row (255), past it on a 250 px one (175).
    expect(play(steady).done).toEqual([])
    cleanup()
    const at250 = play([...steady, { t: 16 * 29 + 2000, dx: 0 }], { on: e => (e.t === 16 * 14 ? (resized(250), undefined) : undefined) })
    expect(at250.done).toEqual(['Trash a'])
  })

  it('is watched only on a row that has moved, and no longer once that row is gone', () => {
    const watched = new Set<Element>()
    let made = 0
    vi.stubGlobal(
      'ResizeObserver',
      class {
        el?: Element
        constructor() {
          made++
        }
        observe(el: Element) {
          watched.add((this.el = el))
        }
        unobserve() {}
        disconnect() {
          if (this.el) watched.delete(this.el)
        }
      },
    )
    expect(play(SWIPE).done).toEqual(['Trash a'])
    // Of the rows drawn, only the one swiped.
    expect(document.querySelectorAll('.swipe').length).toBeGreaterThan(1)
    expect(made).toBe(1)
    cleanup()
    expect(watched.size).toBe(0)
  })
})

describe('replay: a recorded swipe log played through real rows', () => {
  /** Records a play of these events and gives the log, as the app's stdout would have it. */
  const recordOf = (events: readonly Wheel[], options?: Parameters<typeof play>[1]) => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    const ran = play(events, options)
    logSwipesTo(null)
    cleanup()
    return { log: lines.join('\n'), ran }
  }

  it('does what the recording did, and says what the app did then', () => {
    const second = SWIPE.map(e => ({ ...e, t: e.t + 3000 }))
    const { log, ran } = recordOf([...SWIPE, ...GLIDE, ...second])
    expect(ran.done).toEqual(['Trash a', 'Trash b'])
    const again = replay(log)
    expect(again.recorded).toEqual(['Trash a', 'Trash b'])
    expect(again.done).toEqual(['Trash a', 'Trash b'])
  })

  it('reads the app’s log file (each line after a time) and leaves other lines out', () => {
    const { log } = recordOf([...SWIPE, ...GLIDE])
    const file = ['[2026-12-21T09:00:00.000Z] Window shown, 412 ms after launch', ...log.split('\n').map(l => `[2026-12-21T09:00:01.000Z] ${l}`)].join('\n')
    expect(swipeRecords(file)).toEqual(swipeRecords(log))
    expect(replay(file).done).toEqual(['Trash a'])
  })

  it('sends each step to the row where the real one was in the list', () => {
    // A swipe over the second row: the replay's rows are named for where they were, so it is b that goes.
    const { log } = recordOf(SWIPE, { on: () => 'b' })
    expect(replay(log)).toMatchObject({ done: ['Trash b'], recorded: ['Trash b'] })
  })
})

/*
 * Swipes recorded on a real Magic Mouse (#220), through mousetouch, in the app with MAIL_SWIPE_LOG=1: the records only,
 * times and sizes of each wheel step and where the row was, no mail. Its steps come two ways: while the fingers move,
 * whole notches (multiples of 48 px) 11 or 22 ms apart; after they lift, a glide in smooth 16 ms frames (now and then 8
 * or 24) that slows, and stalls now and then for a frame or many (101, 266 and 786 ms here) with the list busy.
 */
const capture = (n: number) => readFileSync(`src/fixtures/swipe-capture-${n}.jsonl`, 'utf8')
/** The log up to `t` (the app's clock, as recorded), and the time on the replay's clock (ms from its first step). */
const upTo = (text: string, t: number) => text.split('\n').filter(l => l && (JSON.parse(l) as { t: number }).t <= t).join('\n')
const at = (text: string, t: number) => t - swipeRecords(text).find(r => r.k === 'wheel')!.t

describe('swipes recorded on a real Magic Mouse', () => {
  it('four full swipes, each sending one row away', () => {
    const log = capture(1)
    const ran = replay(log)
    expect(ran.recorded).toEqual(['Trash a', 'Trash b', 'Trash c', 'Trash d'])
    expect(ran.done).toEqual(ran.recorded)
  })

  it('...and the glide of the third, back after 786 ms in steps of 4 to 19 px, moves no row', () => {
    // The commit at 1079339; the glide stalls after 1079449 and comes back on the next row at 1080235, until 1080724.
    const log = upTo(capture(1), 1081000)
    const ran = replay(log, { from: at(log, 1079340) })
    expect(ran.done).toEqual(['Trash a', 'Trash b', 'Trash c'])
    expect(ran.moved.d).toBe(0)
  })

  it('a big swipe’s glide that stalls 266 ms after its commit moves no row (#220, as reported)', () => {
    // Row d sent away at 2109085; its glide goes on, 90 px a frame and slowing, stalls after 2109202 and comes back
    // on e (now under the pointer) at 2109467, 66 px and on down, until 2109634. The app drew e open. (126 ms later the
    // fingers move again, in whole notches from 48 px every 35-90 ms and speeding up: that swipe sends e away.)
    const log = upTo(capture(2), 2109700)
    const ran = replay(log, { from: at(log, 2109086) })
    expect(ran.done).toEqual(['Trash d'])
    expect(ran.moved.e).toBe(0)
  })

  it('a big swipe’s glide that stalls 101 ms after its commit doesn’t send the next row away (#220, as reported)', () => {
    // Six swipes, and the sixth's glide: i sent away at 2116369, its glide 157 px a frame and slowing, a 101 ms
    // stall after 2116478, then on over j, 104 px and on down. The app sent j away too.
    const ran = replay(capture(2))
    expect(ran.recorded).toEqual(['Trash d', 'Trash e', 'Trash f', 'Trash g', 'Trash h', 'Trash i', 'Trash j'])
    expect(ran.done).toEqual(['Trash d', 'Trash e', 'Trash f', 'Trash g', 'Trash h', 'Trash i'])
    expect(ran.moved.j).toBe(0)
  })

  it('a glide that skips 52 ms of its frames after its commit, then comes back at its own speed, moves no row (#220, as reported)', () => {
    // Two swipes up the list, c then b. Row b sent away at 797117; its glide goes on, about 90 px a 16 ms frame and
    // then 40 px an 8 ms one, skips the frames after 797245 (the list busy) and comes back on a, the row above, at
    // 797297 with 38 px, 8 ms frames at the speed it had, and then 1.5 s more of it, slowing to 2 px. Over the 52 ms
    // its first step back read as the glide all but stopped, so the frames after it read as a rise: the app took a
    // with the rest, and sent it away too.
    const ran = replay(capture(3))
    expect(ran.recorded).toEqual(['Trash c', 'Trash b', 'Trash a'])
    expect(ran.done).toEqual(['Trash c', 'Trash b'])
    expect(ran.moved.a).toBe(0)
  })
})

/*
 * A half swipe leaves the row open on Trash, and a press on it sends the row away (#465). A row let go past the button
 * sways back to it for about half a second, the last of it a px or two: it looks at rest, and a press then did nothing.
 * Recorded on a Magic Mouse (capture 45): three half swipes in whole notches, let go 21, 26 and 46 px past the button.
 */
describe('a press on the button a half swipe left open (#465)', () => {
  const log = capture(45)
  const records = swipeRecords(log)
  const ends = records.filter(r => r.k === 'end' && r.gliding === false)

  it('the recording’s two presses each send their row away', () => {
    // The rows were c and then d by the time of each (the real list had gained a row above).
    expect(replay(log).done).toEqual(['Trash c', 'Trash d'])
  })

  for (const end of ends) {
    it(`a half swipe let go at ${end.x} px, its Trash pressed 100 ms to 2 s after, sends the row away every time`, () => {
      const start = records.findLast(r => r.k === 'end' && r.t < end.t)?.t ?? -Infinity
      // Its wheel steps and end only: not the press after the swipe before it.
      const stroke = log.split('\n').filter(l => { const r = l ? (JSON.parse(l) as { k: string; t: number }) : null; return r && r.k !== 'commit' && r.t > start && r.t <= end.t }).join('\n')
      const after = at(stroke, end.t)
      const pos = swipeRecords(stroke).findLast(r => r.k === 'wheel')!.pos as number
      const id = String.fromCharCode(97 + pos)
      const dropped: number[] = []
      for (const delay of [100, 150, 200, 250, 300, 350, 400, 450, 500, 600, 700, 800, 1000, 1500, 2000]) {
        const ran = replay(stroke, { presses: [{ t: after + delay, pos }] })
        if (ran.done.join() !== `Trash ${id}`) dropped.push(delay)
        cleanup()
      }
      expect(dropped).toEqual([])
    })
  }

  it('...but a row let go short of the button and still sliding open to it isn’t sent away by a press then', () => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    // Six steps of 10 px, a frame apart: let go 60 px out, it springs on to the 84 px button.
    const short: Wheel[] = Array.from({ length: 6 }, (_, i) => ({ t: 16 * (i + 1), dx: 10 }))
    const end = 16 * 6 + 120
    expect(play(short, { presses: [{ t: end + 16 }] }).done).toEqual([])
    expect(swipeRecords(lines.join('\n')).filter(r => r.k === 'press')).toEqual([expect.objectContaining({ action: 'removes', phase: 'open', opened: false })])
    cleanup()
    lines.length = 0
    const ran = play(short, { presses: [{ t: end + 400 }] })
    expect(ran.done).toEqual(['Trash a'])
  })
})

/*
 * A stray flick (#488), recorded on a Magic Mouse (capture 53): a vertical scroll on row 23 ends at 3435523, and at
 * 3438066 row 24 gets two sideways notches 11 ms apart (96 px), nothing more. Two clearly sideways steps decided a
 * swipe, and 84 px of finger travel opened the row to Flag. The swipes on row 24 after it (three steps, then sixteen)
 * and row 25's (sent away) were meant.
 */
/*
 * A double delete on a busy machine (#497), recorded on a Magic Mouse (capture 55, load about 22 on 32 threads): row 31
 * (w, 20th in the list) swiped, its events late and merged (3897 px in one, 470 ms after the first notch), the row
 * drawn only 25 px; the fingers lifted (a glide of 75 to 32 px a frame onto the row below, the list scrolled 96 px)
 * and swiped again at once, in notches 11 ms apart, from 1166716. Row 31 had committed at its wheel's end, 33 ms
 * before (1166683 on the wheel's clock), and that second stroke rose past the slowest since and took row 32 (x), which
 * had slid into its place, and its glide sent x away 1.0 s after w.
 */
describe('a second push begun as the first committed, on a busy machine (#497)', () => {
  it('sends only the row it was aimed at away; the swipes before still send theirs', { timeout: 30_000 }, () => {
    const log = capture(55)
    const ran = replay(log)
    expect(ran.recorded).toEqual(['Trash b', 'Trash e', 'Trash d', 'Trash w', 'Trash x'])
    expect(ran.done).toEqual(['Trash b', 'Trash e', 'Trash d', 'Trash w'])
  })

  it('...and moves no other row after its commit', { timeout: 30_000 }, () => {
    const text = upTo(capture(55), 1168000)
    const ran = replay(text, { from: at(text, 1166702) })
    expect(Object.entries(ran.moved).filter(([id, px]) => id !== 'w' && px > 0)).toEqual([])
  })
})

describe('a stray flick of two notches (#488)', () => {
  const log = capture(53)
  /** The furthest any row was drawn from rest between these two times (the app's clock), the recording played to the second. */
  const movedBetween = (from: number, to: number) => {
    const text = upTo(log, to)
    return Math.max(...Object.values(replay(text, { from: at(text, from) }).moved))
  }

  it('opens no row', { timeout: 30_000 }, () => {
    expect(movedBetween(3438000, 3438300)).toBe(0)
  })

  it('...while the swipes after it, of three notches and of sixteen, each open row 24 to its button', { timeout: 30_000 }, () => {
    expect(movedBetween(3440100, 3440400)).toBeGreaterThanOrEqual(84)
    cleanup()
    expect(movedBetween(3442500, 3443200)).toBeGreaterThanOrEqual(84)
  })

  it('...and row 25’s swipe still sends its row away, and the five presses before each send theirs', { timeout: 30_000 }, () => {
    const ran = replay(log)
    expect(ran.recorded).toEqual(['Trash b', 'Trash a', 'Trash d', 'Trash e', 'Trash c', 'Trash z'])
    expect(ran.done).toEqual(ran.recorded)
    expect(ran.done.filter((_, i) => ran.when[i]! >= at(log, 3482000))).toEqual([expect.stringMatching(/^Trash /)])
  })
})

/*
 * A brush of the mouse's surface (#750), from the swipe log of a Magic Mouse on Linux: the pointer passed over rows
 * and a finger touched the surface as the mouse moved, so each row got a few sideways notches, quickly, and nothing
 * more: 48, 48, 48 within 33 ms (the row ended open to Flag, at -90), and -48, -96 within 35 ms (open, at 86). A meant
 * swipe of only three notches takes longer (90 and 100 ms, captures 6b and 53); a quick one goes on past them.
 */
describe('a brush of the mouse’s surface, a few quick notches (#750)', () => {
  const brushes: Wheel[][] = [
    [{ t: 0, dx: 48 }, { t: 16, dx: 48 }, { t: 33, dx: 48 }],
    [{ t: 0, dx: -48 }, { t: 35, dx: -96 }],
  ]
  it.each(brushes.map(b => [b.map(w => w.dx).join(', '), b] as const))('%s opens no row: it springs back closed', (_, brush) => {
    const lines: string[] = []
    logSwipesTo(line => lines.push(line))
    const ran = play(brush)
    expect(ran.done).toEqual([])
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('rest')
    expect(shownX(rowEl('a')!)).toBe(0)
    expect(ran.moved).toMatchObject({ b: 0, c: 0, d: 0 })
    // The log says so.
    expect(swipeRecords(lines.join('\n')).filter(r => r.k === 'end')).toEqual([expect.objectContaining({ brush: true })])
  })

  it.each([140, 180, 250, 400])('...and a second brush %i ms after the first, the row still springing back closed, opens it no more', gap => {
    const ran = play([0, 16, 33, 33 + gap, 49 + gap, 66 + gap].map(t => ({ t, dx: 48 })))
    expect(ran.done).toEqual([])
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('rest')
  })

  it('...and one on a row already open, on past its button, leaves it open', () => {
    const ran = play([...[0, 45, 100].map(t => ({ t, dx: -48 })), ...[2000, 2016, 2033].map(t => ({ t, dx: -48 }))])
    expect(ran.done).toEqual([])
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('open')
  })

  it('...but three notches as slowly as a meant short swipe (capture 53) open the row to its button', () => {
    const ran = play([{ t: 0, dx: -48 }, { t: 45, dx: -48 }, { t: 100, dx: -48 }])
    expect(ran.moved.a).toBeGreaterThanOrEqual(84)
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('open')
  })

  it('...and a quick swipe that goes on past three notches opens it, all its travel counting', () => {
    const ran = play([0, 11, 22, 33, 44].map(t => ({ t, dx: 48 })))
    expect(ran.moved.a).toBeGreaterThanOrEqual(84)
    expect(document.querySelector('.swipe')!.getAttribute('data-phase')).toBe('open')
  })

  it('...and a long run of quick notches still sends the row away', () => {
    const ran = play(Array.from({ length: 24 }, (_, i) => ({ t: 11 * i, dx: 48 })))
    expect(ran.done).toEqual(['Trash a'])
  })
})
