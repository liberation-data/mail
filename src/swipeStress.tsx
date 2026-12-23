import { act, cleanup, render } from '@testing-library/react'
import { vi } from 'vitest'
import { logSwipesTo } from './swipe'
import { type Labelled, type Outcome, type Perturbation, type Stall, type Step, type SwipeRecord, perturb } from './swipeStrokes'
import { List, freshTime, shownX } from './swipeTesting'

/*
 * For tests only (#397): a labelled recording (swipeStrokes.ts) played through real SwipeRows, the page held up as a
 * Perturbation says: its fake clock stopped for the stall, then what came due run at once, the events that waited
 * before or after the timers (swipeStress.dom.test.tsx).
 */

interface FakeClock {
  now: number
  timers?: Map<number, { callAt: number }>
  jump: (ms: number) => number
  tick: (ms: number) => number
}
const clock = () => (globalThis.setTimeout as unknown as { clock: FakeClock }).clock

/**
 * The page held up for `ms`: nothing runs, then what came due runs at once. `inputFirst`: the events that waited are
 * handled before the timers that came due (a browser gives input first), else after them.
 */
function stallPage(ms: number, inputFirst: boolean, deliver: () => void) {
  const c = clock()
  if (!inputFirst) {
    act(() => void c.jump(ms))
    deliver()
    return
  }
  const end = c.now + ms
  // As clock.jump does, but the clock moved on before the timers run, so the events come first.
  for (const timer of c.timers?.values() ?? []) if (timer.callAt < end) timer.callAt = end
  c.jump(0)
  c.now = end
  deliver()
  act(() => void c.tick(0))
}

/**
 * Plays a labelled recording, perturbed, through real rows, and reads what came of each stroke. The test fakes
 * timers, matchMedia and rows' size (`rowsAre`). `log`: also the swipe log's lines, for a failing case.
 */
export function stress(rec: Labelled, p: Perturbation = {}, { log }: { log?: string[] } = {}): Outcome {
  const steps = perturb(rec.steps, p)
  const rows = Math.max(0, ...steps.map(s => s.pos ?? 0)) + rec.commits.length + 6
  const ids = Array.from({ length: rows }, (_, i) => `r${i}`)
  const done: string[] = []
  // The page's gesture is kept from one play to the next: this one's times start far on from the last's, and the next's
  // far on from this one's end.
  const base = freshTime()
  for (let t = 0; t < (steps.at(-1)?.t ?? 0) + 10_000; t += 50_000) freshTime()
  let lastStroke = -1
  const commits: { t: number; stroke: number; id: string }[] = []
  const rowIds = new Map<number, string>()
  let dispatching: string | null = null
  let now = 0
  logSwipesTo(line => {
    log?.push(line)
    const r = JSON.parse(line.slice('swipe-log '.length)) as SwipeRecord
    if (r.k === 'wheel' && r.row !== null && dispatching) rowIds.set(r.row, dispatching)
    if (r.k === 'commit' && r.ignored !== true) {
      commits.push({ t: now, stroke: lastStroke, id: rowIds.get(r.row ?? -1) ?? '?' })
      onCommit()
    }
  })
  // On a whole second of the page's clock, so its frames fall the same way each play.
  act(() => void vi.advanceTimersByTime(1000 - (performance.now() % 1000)))
  render(<List ids={ids} done={done} />)
  const xs = () => new Map([...document.querySelectorAll<HTMLElement>('[data-id]')].map(row => [row.dataset.id!, shownX(row.querySelector('.swipe')!)] as const))

  // Each commit: where the other rows were, to see whether the rest of its stroke moves one.
  let watch: { stroke: number; id: string; at: Map<string, number>; flagged: Set<string>; until: number } | null = null
  const carryOvers: Outcome['carryOvers'][number][] = []
  const pendingStalls: Stall[] = [...(p.stalls ?? [])].sort((a, b) => a.at - b.at)
  let afterCommit = 0
  let stalls = 0
  function onCommit() {
    const c = commits.at(-1)!
    if (commits.slice(0, -1).some(o => o.stroke === c.stroke)) carryOvers.push({ stroke: c.stroke, kind: 'commit', id: c.id, t: now })
    // No glide lasts past SPENT_MAX_MS (2.5 s) after the commit: watched a little longer, the springs settling.
    watch = { stroke: c.stroke, id: c.id, at: xs(), flagged: new Set(), until: now + 3500 }
    const s = p.afterCommit?.[afterCommit++ % (p.afterCommit.length || 1)]
    if (s) {
      pendingStalls.push({ ...s, at: now + s.at })
      pendingStalls.sort((a, b) => a.at - b.at)
    }
  }
  const look = () => {
    if (!watch) return
    if (lastStroke !== watch.stroke || now > watch.until) {
      watch = null
      return
    }
    for (const [id, x] of xs()) {
      if (id === watch.id || watch.flagged.has(id)) continue
      // Only away from rest: a row the stroke drew before its commit (the pointer moved onto it, then onto the row that
      // went) springs back to rest after, and that is not the stroke moving it (capture-24, stalls anywhere, seed 12).
      const px = Math.abs(x) - Math.abs(watch.at.get(id) ?? 0)
      if (px > 1) {
        watch.flagged.add(id)
        carryOvers.push({ stroke: watch.stroke, kind: 'moved', id, px, t: now })
      }
    }
  }
  const send = (s: Step, at = s) => {
    const target = document.querySelectorAll<HTMLElement>('.swipe')[s.pos ?? 0]
    lastStroke = s.stroke
    if (!target) return
    const ev = new WheelEvent('wheel', { deltaX: s.dx, deltaY: s.dy ?? 0, deltaMode: s.mode ?? 0, bubbles: true, cancelable: true })
    Object.defineProperty(ev, 'timeStamp', { value: base + at.t })
    dispatching = target.closest<HTMLElement>('[data-id]')?.dataset.id ?? null
    act(() => void target.dispatchEvent(ev))
    dispatching = null
    look()
  }
  const advance = (to: number) => {
    // Sampled a frame at a time while anything may move; idle gaps in one go.
    while (now < to) {
      const by = to - now > 2500 && !watch ? to - now - 1500 : Math.min(16, to - now)
      act(() => void vi.advanceTimersByTime(by))
      now += by
      look()
    }
  }
  let i = 0
  const end = (steps.at(-1)?.t ?? 0) + 3000
  while (i < steps.length || now < end) {
    const stall = pendingStalls[0]
    const nextT = i < steps.length ? steps[i]!.t : end
    if (stall && stall.at <= nextT) {
      pendingStalls.shift()
      stalls++
      advance(Math.max(now, stall.at))
      const until = now + stall.ms
      const waited: Step[] = []
      while (i < steps.length && steps[i]!.t <= until) waited.push(steps[i++]!)
      const deliver = () => {
        now = until
        if (stall.delivery === 'late') for (const s of waited) send(s)
        else if (stall.delivery === 'bunched' && waited.length) {
          const last = waited.at(-1)!
          send({ ...last, dx: waited.reduce((a, s) => a + s.dx, 0), dy: waited.reduce((a, s) => a + (s.dy ?? 0), 0) })
        } else if (waited.length) lastStroke = waited.at(-1)!.stroke
      }
      stallPage(stall.ms, stall.inputFirst, deliver)
      look()
      continue
    }
    if (i >= steps.length) {
      advance(end)
      break
    }
    advance(nextT)
    send(steps[i++]!)
  }
  logSwipesTo(null)
  cleanup()
  const committed = new Set(commits.map(c => c.stroke))
  const meant = rec.intended
  return {
    commits,
    carryOvers,
    dead: [...meant].filter(s => !committed.has(s)),
    stalls,
    extra: [...new Set(commits.filter((c, k) => !meant.has(c.stroke) && !commits.slice(0, k).some(o => o.stroke === c.stroke)).map(c => c.stroke))],
  }
}

/**
 * Rows as wide as the recorded ones, 80 px high, until `rowsBack`. Not a spy: one would keep every call, and a long
 * recording draws rows hundreds of thousands of times.
 */
const realRect = HTMLElement.prototype.getBoundingClientRect
export function rowsAre(width: number) {
  HTMLElement.prototype.getBoundingClientRect = () => ({ top: 0, bottom: 80, height: 80, width, left: 0, right: width, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
}
export const rowsBack = () => void (HTMLElement.prototype.getBoundingClientRect = realRect)
