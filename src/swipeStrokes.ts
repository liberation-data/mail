/*
 * For tests only (#397), and for the real-window run (electron/e2e-swipe-stress.mjs): no imports, so Node loads it as
 * it is. Every swipe recorded on a real Magic Mouse, labelled, and played (swipeStress.tsx) with the page held up
 * (stalls), its events late, bunched or lost, its frame rate and the hand's speed changed, and what came of each finger
 * stroke checked against what the person meant (swipeStress.dom.test.tsx).
 *
 * Ground truth comes from the raw wheel steps (`strokes`), not from what the app did then: on Linux, through mousetouch,
 * fingers on the mouse send whole notches (multiples of 48 px, give or take 2) 11 or 22 ms apart, and the glide after
 * they lift sends smooth steps a frame apart that only slow. A new stroke starts:
 *   - at the first step across, after 2.5 s with none (no glide lasts that long), or going the other way;
 *   - after a pause of more than 150 ms, when two of its first three steps are notches, and the step before the pause was
 *     a notch too (fingers that left no glide), or the first goes more than 1.5 times as fast as the glide before would
 *     have slowed to by then (0.998 a ms), or that glide had all but stopped;
 *   - without a pause, when its next two steps are notches going more than twice as fast as the step before, after at
 *     least two steps that didn't speed up (a glide decaying, then fingers again).
 * A tail only decays, so it never starts one: a glide back after a stall comes with a frame's travel at the speed it
 * had slowed to. Nor does a start less than 150 ms after a commit, the same way (swipe.tsx, REACT_MS): the person began
 * it before they could see the row go, so it is the push that sent it (#497, capture 55: notches again 26 ms after). A stroke's first commit is what the person meant; another commit made by the same stroke, or any row
 * moved by it after its commit (away from rest: one it drew before springs back), is a carry-over (#220).
 */

/** One line of the swipe log (src/swipe.tsx `record`): a wheel step and what the swipe made of it, a commit, a swipe's end, a press on a button that did nothing. */
export type SwipeRecord = { readonly k: 'wheel' | 'commit' | 'end' | 'press'; readonly t: number; readonly row: number | null } & Readonly<Record<string, unknown>>

/**
 * The swipe log's records in some text: the app's log file (each line after a time), its stdout, lines pasted from
 * either, or the records alone, one JSON object a line (src/fixtures/swipe-capture-*.jsonl). Other lines are left out.
 */
export function swipeRecords(text: string): SwipeRecord[] {
  return text.split('\n').flatMap(line => {
    const at = line.indexOf('swipe-log {')
    if (at >= 0) return [JSON.parse(line.slice(at + 'swipe-log '.length)) as SwipeRecord]
    return line.startsWith('{"k":') ? [JSON.parse(line) as SwipeRecord] : []
  })
}

export interface Step {
  readonly t: number
  readonly dx: number
  readonly dy?: number
  readonly mode?: number
  readonly pos?: number
  /** Which finger stroke the step is part of (`strokes`), -1 before the first. */
  readonly stroke: number
}

const NOTCH = 48
const notch = (v: number) => {
  const a = Math.abs(v)
  return a >= NOTCH - 3 && Math.min(a % NOTCH, NOTCH - (a % NOTCH)) <= 2
}
const DECAY = 0.998
/** A person sees a change and acts on it in this long at the quickest (swipe.tsx, REACT_MS). */
const REACT_MS = 150

/** The wheel steps of a recording, each with its stroke, on the recording's clock (ms from its first step). */
export function strokes(records: readonly SwipeRecord[]): Step[] {
  const wheel = records.filter(r => r.k === 'wheel')
  const t0 = wheel[0]?.t ?? 0
  const side = wheel.filter(r => (r.dx as number) !== 0)
  const made = records.filter(r => r.k === 'commit' && r.ignored !== true).map(r => r.t)
  const starts = new Set<SwipeRecord>()
  let pv = 0
  let pt = -Infinity
  let pdir = 0
  let calm = 0
  side.forEach((x, i) => {
    const dx = x.dx as number
    const dt = x.t - pt
    const dir = Math.sign(dx)
    let start = false
    if (!Number.isFinite(pt) || dt > 2500 || dir !== pdir) start = true
    else {
      const next = side.slice(i, i + 3)
      const notches = next.filter(y => notch(y.dx as number)).length >= 2
      // After fingers that left no glide (their last step a notch), notches again are new fingers.
      if (dt > 150) start = notches && (notch(side[i - 1]!.dx as number) || Math.abs(dx) / 16 > 1.5 * pv * DECAY ** dt || pv * DECAY ** dt < 0.3)
      else if (next.length >= 2) {
        const v2 = (Math.abs(next[0]!.dx as number) + Math.abs(next[1]!.dx as number)) / Math.max(next[1]!.t - pt, 8)
        start = notches && v2 > 2 * pv && calm >= 2
      }
      if (start && made.some(t => x.t >= t && x.t - t < REACT_MS)) start = false
    }
    const v = Math.abs(dx) / Math.max(dt, 8)
    if (start) {
      starts.add(x)
      calm = 0
    } else calm = v < pv * 1.15 ? calm + 1 : 0
    pv = dt < 150 ? v : Math.abs(dx) / 16
    pt = x.t
    pdir = dir
  })
  let stroke = -1
  return wheel.map(r => {
    if (starts.has(r)) stroke++
    return { t: r.t - t0, dx: r.dx as number, dy: r.dy as number, mode: r.mode as number, pos: (r.pos as number | null) ?? 0, stroke }
  })
}

export interface Labelled {
  readonly steps: Step[]
  /** The strokes whose commit the person meant (the first commit each made in the recording). */
  readonly intended: ReadonlySet<number>
  /** The recording's commits: when (recording clock, ms from the first step), by which stroke, and what they were. */
  readonly commits: ReadonlyArray<{ t: number; stroke: number; carryOver: boolean }>
  readonly width: number
}

/** A recording, its steps by stroke and its commits labelled: each by the stroke of the last step before it. */
export function label(text: string): Labelled {
  const records = swipeRecords(text)
  const steps = strokes(records)
  const t0 = records.find(r => r.k === 'wheel')?.t ?? 0
  const commits: { t: number; stroke: number; carryOver: boolean }[] = []
  const seen = new Set<number>()
  for (const c of records.filter(r => r.k === 'commit' && r.ignored !== true)) {
    const t = c.t - t0
    const stroke = steps.findLast(s => s.t <= t)?.stroke ?? -1
    commits.push({ t, stroke, carryOver: seen.has(stroke) })
    seen.add(stroke)
  }
  const width = (records.find(r => r.k === 'wheel' && typeof r.w === 'number')?.w as number | undefined) ?? 364
  return { steps, intended: new Set(commits.filter(c => !c.carryOver).map(c => c.stroke)), commits, width }
}

/**
 * The carry-overs known and not yet fixed, by recording: capture 55's push begun as its 4th commit's row went (stroke
 * 9) still moves the next row now and then, and may take it (#514). Only that is known: one by any other stroke, or
 * that stroke moving a second row or taking one twice, still counts, here and in the real window
 * (electron/e2e-swipe-stress.mjs, which names a row by `row`, not `id`).
 */
export const KNOWN_CARRY: Readonly<Record<string, { readonly issue: string; readonly stroke: number }>> = { 'capture-55': { issue: '#514', stroke: 9 } }
/** The carry-overs of a play of `name` that aren't known (KNOWN_CARRY): all of the known stroke's if they are more than one row, taken at most once. */
export const unknownCarryOvers = <C extends { readonly stroke: number; readonly kind: string; readonly id?: string; readonly row?: number | null }>(name: string, carryOvers: readonly C[]): C[] => {
  const known = KNOWN_CARRY[name]
  const of = carryOvers.filter(c => c.stroke === known?.stroke)
  const oneRow = new Set(of.map(c => c.id ?? c.row)).size <= 1 && of.filter(c => c.kind === 'commit').length <= 1
  return oneRow ? carryOvers.filter(c => c.stroke !== known?.stroke) : [...carryOvers]
}

/** A seeded random, so a case is the same each run. */
export const random = (seed: number) => {
  let s = (seed * 2654435761) >>> 0 || 1
  return () => (s = (s * 1664525 + 1013904223) >>> 0) / 2 ** 32
}

/** How a stall delivers what came during it: each late on its own, bunched into one, or lost (as recorded). */
export type Delivery = 'late' | 'bunched' | 'lost'
export interface Stall {
  /** ms on the page's clock; or, `afterCommit`, ms after each commit begins (the re-render as the row leaves). */
  readonly at: number
  readonly ms: number
  readonly delivery: Delivery
  /** At its end, the events go first and then the timers that came due, or the other way. */
  readonly inputFirst: boolean
}
export interface Perturbation {
  /** The hand's speed, times (1 as recorded): every time between steps divided by it. */
  readonly speed?: number
  /** Each step's time moved by up to this many ms either way. */
  readonly jitter?: number
  /** The page's frame rate: 60 adds together the steps in each 16.7 ms frame; 120 splits each glide frame in two. */
  readonly hz?: 60 | 120
  /** Stalls at fixed times. */
  readonly stalls?: readonly Stall[]
  /** Stalls each this long after a commit begins, one per commit, in turn. */
  readonly afterCommit?: readonly Stall[]
  readonly seed?: number
}

/** Gaps longer than this (a person reading) are cut to it: no swipe state outlives 2.5 s. */
const IDLE_MS = 4000

/** The steps as the page would get them, the hand's speed, jitter and frame rate changed (stalls are the player's). */
export function perturb(steps: readonly Step[], p: Perturbation = {}): Step[] {
  const next = random(p.seed ?? 1)
  const speed = p.speed ?? 1
  let out: Step[] = []
  let last = 0
  for (const [i, s] of steps.entries()) {
    const gap = i ? (s.t - steps[i - 1]!.t) / speed : 0
    last = i ? last + Math.min(gap, IDLE_MS) : 0
    out.push({ ...s, t: last })
  }
  if (p.jitter) {
    let prev = -Infinity
    out = out.map(s => {
      const t = Math.max(prev + 0.1, s.t + (next() * 2 - 1) * p.jitter!)
      prev = t
      return { ...s, t }
    })
  }
  if (p.hz === 60) {
    const frame = 1000 / 60
    const merged: Step[] = []
    for (const s of out) {
      const m = merged.at(-1)
      if (m && Math.floor(m.t / frame) === Math.floor(s.t / frame) && (m.pos ?? 0) === (s.pos ?? 0)) merged[merged.length - 1] = { ...s, dx: m.dx + s.dx, dy: (m.dy ?? 0) + (s.dy ?? 0) }
      else merged.push(s)
    }
    out = merged
  } else if (p.hz === 120) {
    const split: Step[] = []
    for (const [i, s] of out.entries()) {
      const dt = i ? s.t - out[i - 1]!.t : 0
      if (dt >= 14 && dt < 40 && s.dx && !notch(s.dx) && Math.abs(s.dx) >= 2) {
        const half = Math.round(s.dx / 2)
        split.push({ ...s, t: s.t - dt / 2, dx: half, dy: 0 }, { ...s, dx: s.dx - half })
      } else split.push(s)
    }
    out = split
  }
  return out
}

export interface Outcome {
  /** Commits: page time, the stroke whose step came last before, and the row. */
  readonly commits: ReadonlyArray<{ t: number; stroke: number; id: string }>
  /** Carry-overs: a second commit by one stroke, or a row other than the committed one moved away from rest by it after its commit. */
  readonly carryOvers: ReadonlyArray<{ stroke: number; kind: 'commit' | 'moved'; id: string; px?: number; t: number }>
  /** Strokes the person meant to commit that didn't. */
  readonly dead: readonly number[]
  /** Commits by strokes that committed nothing in the recording (a stroke taken further: not a carry-over). */
  readonly extra: readonly number[]
  /** How many stalls the page had. */
  readonly stalls: number
}

/** The kinds of perturbation the table has, each made from a seed. */
export const KINDS: Record<string, (seed: number) => Perturbation> = {
  none: () => ({}),
  'stall after commit, lost': seed => ({ seed, afterCommit: commitStalls(seed, 'lost') }),
  'stall after commit, late, input first': seed => ({ seed, afterCommit: commitStalls(seed, 'late', true) }),
  'stall after commit, late, timers first': seed => ({ seed, afterCommit: commitStalls(seed, 'late', false) }),
  'stall after commit, bunched': seed => ({ seed, afterCommit: commitStalls(seed, 'bunched', seed % 2 === 0) }),
  'stalls anywhere': seed => ({ seed, stalls: anywhere(seed) }),
  jitter: seed => ({ seed, jitter: 2 + (seed % 4) }),
  '60 Hz': seed => ({ seed, hz: 60, jitter: seed > 1 ? 1.5 : 0 }),
  '120 Hz': seed => ({ seed, hz: 120, jitter: seed > 1 ? 1.5 : 0 }),
  speed: seed => ({ seed, speed: 0.8 + random(seed)() * 0.45 }),
  everything: seed => {
    const next = random(seed * 7)
    return { seed, speed: 0.8 + next() * 0.45, jitter: next() * 3, hz: next() < 0.5 ? 60 : 120, afterCommit: commitStalls(seed, (['lost', 'late', 'bunched'] as const)[seed % 3]!, next() < 0.5), stalls: anywhere(seed + 1) }
  },
}

/** A stall 0-150 ms (now and then up to 300) after each commit, 10-200 ms long. */
function commitStalls(seed: number, delivery: Delivery, inputFirst = true): Stall[] {
  const next = random(seed * 31 + delivery.length)
  return Array.from({ length: 24 }, () => ({ at: next() < 0.85 ? next() * 150 : 150 + next() * 150, ms: 10 + next() * 190, delivery, inputFirst }))
}

/** Stalls anywhere, about one each 400 ms of the first 120 s, 10-200 ms long, any delivery. */
function anywhere(seed: number): Stall[] {
  const next = random(seed * 17 + 3)
  const out: Stall[] = []
  for (let t = next() * 400; t < 400_000; t += 100 + next() * 600) out.push({ at: t, ms: 10 + next() * 190, delivery: (['lost', 'late', 'bunched'] as const)[Math.floor(next() * 3)]!, inputFirst: next() < 0.5 })
  return out
}

