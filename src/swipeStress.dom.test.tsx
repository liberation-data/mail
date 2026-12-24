// @vitest-environment happy-dom
import { readFileSync, writeFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { logSwipesTo } from './swipe'
import { rowsAre, rowsBack, stress } from './swipeStress'
import { KINDS, KNOWN_CARRY, type Labelled, type Outcome, label, unknownCarryOvers } from './swipeStrokes'

/*
 * Every swipe recorded on a real Magic Mouse (#397, part of #220), played through real rows as recorded and then with
 * the page held up after each commit and anywhere, its events late, bunched or lost, the frame rate and the hand's
 * speed changed (swipeStress.tsx). A row the person didn't swipe must never move or be removed (a carry-over); a stroke
 * the person committed should still commit (a dead swipe is less bad: they can swipe again).
 *
 * The recordings: src/fixtures/swipe-capture-1/-2/-3/-55.jsonl (3 as `reported-3`) and src/fixtures/swipe-stress/*.jsonl (records only: times,
 * sizes, row numbers and the log's fixed words). capture-6 was two sessions of the app, so 6a and 6b; capture-28 holds
 * capture-27, the carry-over reported onto "the row above". Those without commits (3, 8, 22, 23, 25b, 29, 30, 31) still must not carry over.
 * 29 to 32 came after the notch rule (#395) was tuned on the others, and were left out of it: scrolling with a few
 * sideways notches (31 none), and one swipe that commits (32).
 *
 * The normal run plays each recording once per kind (one seed). MAIL_SWIPE_STRESS=<n> plays n seeds of each and writes
 * the table to MAIL_SWIPE_STRESS_OUT (a JSON file), failing on any carry-over.
 */

const fixture = (path: string) => readFileSync(path, 'utf8')
export const RECORDINGS: Record<string, string> = {
  'capture-1': 'src/fixtures/swipe-capture-1.jsonl',
  'capture-2': 'src/fixtures/swipe-capture-2.jsonl',
  // The carry-over reported after those (a session of its own, not swipe-stress/capture-3.jsonl).
  'reported-3': 'src/fixtures/swipe-capture-3.jsonl',
  // A busy machine (#497): the second push begun 26 ms after row 31's commit took row 32, 1.0 s later.
  'capture-55': 'src/fixtures/swipe-capture-55.jsonl',
  ...Object.fromEntries(['5', '6a', '6b', '7', '24', '28', '3', '8', '22', '23', '25b', '29', '30', '31', '32'].map(n => [`capture-${n}`, `src/fixtures/swipe-stress/capture-${n}.jsonl`])),
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'requestAnimationFrame', 'cancelAnimationFrame', 'performance', 'Date'] })
  vi.stubGlobal('matchMedia', () => ({ matches: false, addEventListener() {}, removeEventListener() {} }))
})
afterEach(() => {
  rowsBack()
  logSwipesTo(null)
  vi.useRealTimers()
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

const labelled = new Map<string, Labelled>()
const rec = (name: string) => {
  if (!labelled.has(name)) labelled.set(name, label(fixture(RECORDINGS[name]!)))
  return labelled.get(name)!
}
const run = (name: string, kind: string, seed: number): Outcome => {
  const r = rec(name)
  rowsAre(r.width)
  return stress(r, KINDS[kind]!(seed))
}

describe('the labels, from the raw steps', () => {
  it('known carry-overs: capture-2’s 7th commit (#220), capture-27’s 3rd, “the row above”, and the reported 3rd', () => {
    expect(rec('reported-3').commits.map(c => c.carryOver)).toEqual([false, false, true])
    expect(rec('capture-2').commits.map(c => c.carryOver)).toEqual([false, false, false, false, false, false, true])
    expect(rec('capture-28').commits.map(c => c.carryOver)).toEqual([false, false, true])
  })
  it('capture-55’s 5th commit, by a push begun 26 ms after the 4th’s commit, is a carry-over of it (#497: REACT_MS)', () => {
    expect(rec('capture-55').commits.map(c => c.carryOver)).toEqual([false, false, false, false, true])
  })
  it('only capture 55’s push after its 4th commit is known to carry over (#514): a carry-over by any other stroke counts', () => {
    expect(rec('capture-55').commits[4]!.stroke).toBe(KNOWN_CARRY['capture-55']!.stroke)
    const carried = [{ stroke: 9, kind: 'commit' }, { stroke: 8, kind: 'moved' }]
    expect(unknownCarryOvers('capture-55', carried)).toEqual([{ stroke: 8, kind: 'moved' }])
    expect(unknownCarryOvers('capture-2', carried)).toEqual(carried)
  })
  it('#514’s carry-over is one row, taken once: a second row or a second take by that stroke counts', () => {
    const one = [{ stroke: 9, kind: 'moved', id: 'r23' }, { stroke: 9, kind: 'commit', id: 'r23' }]
    expect(unknownCarryOvers('capture-55', one)).toEqual([])
    const rows = [{ stroke: 9, kind: 'moved', id: 'r23' }, { stroke: 9, kind: 'moved', id: 'r24' }]
    expect(unknownCarryOvers('capture-55', rows)).toEqual(rows)
    const twice = [{ stroke: 9, kind: 'commit', id: 'r23' }, { stroke: 9, kind: 'commit', id: 'r23' }]
    expect(unknownCarryOvers('capture-55', twice)).toEqual(twice)
    // The real window names a row by `row`, not `id`.
    expect(unknownCarryOvers('capture-55', [{ stroke: 9, kind: 'moved', row: 33 }, { stroke: 9, kind: 'commit', row: 34 }])).toHaveLength(2)
  })
  it('every other recorded commit was meant', () => {
    for (const name of Object.keys(RECORDINGS).filter(n => !['capture-2', 'capture-28', 'reported-3', 'capture-55'].includes(n))) expect(rec(name).commits.filter(c => c.carryOver), name).toEqual([])
  })
})

/** One line of the table: what came of a recording under a kind of perturbation, over its seeds. */
interface Cell {
  plays: number
  commits: number
  meant: number
  carryOvers: number
  carryCommits: number
  dead: number
  extra: number
  /** Carry-overs in the known plays by the known stroke (KNOWN_PLAYS, KNOWN_CARRY, #514), not counted in carryOvers. */
  known: number
  /** The plays with a carry-over or a dead stroke, by seed, for a failing case to be played again. */
  failing: { seed: number; carry: Outcome['carryOvers']; dead: Outcome['dead'] }[]
}
const tally = (cell: Cell, seed: number, meant: number, o: Outcome) => {
  cell.plays++
  cell.commits += o.commits.length
  cell.meant += meant
  cell.carryOvers += o.carryOvers.length
  cell.carryCommits += o.carryOvers.filter(c => c.kind === 'commit').length
  cell.dead += o.dead.length
  cell.extra += o.extra.length
  if (o.carryOvers.length || o.dead.length) cell.failing.push({ seed, carry: o.carryOvers, dead: o.dead })
}

/**
 * The fast run's cases the swipe is known to get wrong (#220), each marked to fail as expected, so a change that fixes
 * one says so and the case moves to the passing ones. Key: "recording / kind". None since the notch rule (#395): the
 * seven main got wrong all pass.
 */
const KNOWN: Record<string, string> = {}

const FAST = ['none', 'stall after commit, lost', 'everything']
describe('every recording, as recorded and with the page held up (one seed each)', () => {
  for (const name of Object.keys(RECORDINGS))
    for (const kind of FAST) {
      const key = `${name} / ${kind}`
      // Perturbed, a meant swipe can stay dead (a stall that loses the fingers' travel makes it shorter): the table says
      // how often; only a carry-over fails here.
      ;(KNOWN[key] ? it.fails : it)(`${key}: no carry-over${kind === 'none' ? ', every meant swipe lands' : ''}${KNOWN[key] ? ` (known, #220: ${KNOWN[key]})` : ''}`, { timeout: 30_000 }, () => {
        const o = run(name, kind, 1)
        expect(o.carryOvers).toEqual([])
        if (kind === 'none') expect(o.dead).toEqual([])
      })
    }
})

/*
 * Capture 55's second push, begun as row 31 went (#497), with the page held up 268 ms in it: what came meanwhile
 * arrived as one step of 1192 px. Read as a pause, it made a stroke of its own from there, past REACT_MS, and it rose
 * and took the row that slid in (#506). Its size over the gap says the hand kept moving through it.
 */
describe('a stall’s batch is no pause (#506)', () => {
  for (const [kind, seed] of [['jitter', 3], ['60 Hz', 4], ['everything', 1]] as const)
    it(`capture-55 / ${kind}, seed ${seed}: no carry-over`, { timeout: 30_000 }, () => {
      expect(run('capture-55', kind, seed).carryOvers).toEqual([])
    })
})

describe('the measure', () => {
  it('a row the stroke drew before its commit, springing back to rest after it, is no carry-over (capture-24, stalls anywhere, seed 12)', { timeout: 30_000 }, () => {
    // A 181 ms stall in stroke 29 moved the pointer from row 50 (drawn to 35 px) on to row 49, which went; row 50 was at
    // 6.8 px at the commit and settled to rest. Only a move away from rest is the stroke moving it.
    expect(run('capture-24', 'stalls anywhere', 12).carryOvers).toEqual([])
  })
})

/**
 * Plays from the full stress run (MAIL_SWIPE_STRESS=12) that carry over when the notch rule's pause is cut (swipe.tsx,
 * REST_MS): only that run found them, so the quickest of them are played here too.
 */
const TIMING: [string, string, number, string][] = [
  ['capture-2', 'stalls anywhere', 9, 'REST_MS at 100'],
  ['capture-1', 'everything', 12, 'REST_MS at 100'],
  ['capture-28', 'stalls anywhere', 7, 'REST_MS at 160'],
  ['capture-24', 'stalls anywhere', 5, 'REST_MS at 200'],
]
describe('the notch rule’s pause, at plays the full stress run found', () => {
  for (const [name, kind, seed, cut] of TIMING)
    it(`${name} / ${kind}, seed ${seed}: no carry-over (carries over with ${cut})`, { timeout: 30_000 }, () => {
      expect(run(name, kind, seed).carryOvers).toEqual([])
    })
})

/**
 * Capture 55's plays that still carry over (#514): steps lost in the push read as its slowest yet and restart its stroke,
 * and a stall's batch or the glide after it then rises past that, 424 to 759 ms after the commit (swipe.tsx, FLOOR_MS).
 * Each is marked to fail as expected, so fixing #514 turns it red and the mark goes; the full run leaves them out of
 * its count (that stroke's carry-overs only: KNOWN_CARRY). Key: "recording / kind / seed".
 */
const KNOWN_PLAYS = ['capture-55 / stall after commit, lost / 4', 'capture-55 / stall after commit, lost / 10', 'capture-55 / stalls anywhere / 5', 'capture-55 / stalls anywhere / 6', 'capture-55 / everything / 6', 'capture-55 / everything / 12']
describe('capture 55’s plays still carried over (known, #514)', () => {
  // Played once: any other carry-over in it, or a play that fails some other way, fails the first test, not the mark.
  const played = new Map<string, Outcome>()
  for (const key of KNOWN_PLAYS) {
    const [name, kind, seed] = key.split(' / ') as [string, string, string]
    it(`${key}: no carry-over but by stroke ${KNOWN_CARRY[name]!.stroke}`, { timeout: 30_000 }, () => {
      played.set(key, run(name, kind, Number(seed)))
      expect(unknownCarryOvers(name, played.get(key)!.carryOvers)).toEqual([])
    })
    it.fails(`${key}: no carry-over`, { timeout: 30_000 }, () => {
      expect((played.get(key) ?? run(name, kind, Number(seed))).carryOvers).toEqual([])
    })
  }
})

const STRESS = Number(process.env.MAIL_SWIPE_STRESS ?? 0)
describe.runIf(STRESS > 0)('MAIL_SWIPE_STRESS: every recording, every kind, many seeds', () => {
  const only = process.env.MAIL_SWIPE_STRESS_RECORDINGS?.split(',')
  const kinds = process.env.MAIL_SWIPE_STRESS_KINDS?.split(';') ?? Object.keys(KINDS)
  const table: Record<string, Record<string, Cell>> = {}
  for (const name of Object.keys(RECORDINGS).filter(n => !only || only.includes(n)))
    for (const kind of kinds)
      it(`${name} / ${kind}`, { timeout: 24 * 3600_000 }, () => {
        const cell = ((table[name] ??= {})[kind] = { plays: 0, commits: 0, meant: 0, carryOvers: 0, carryCommits: 0, dead: 0, extra: 0, known: 0, failing: [] })
        for (let seed = 1; seed <= (kind === 'none' ? 1 : STRESS); seed++) {
          const o = run(name, kind, seed)
          // Known (#514): its stroke's carry-overs are kept apart, not counted; any other counts.
          const known = KNOWN_PLAYS.includes(`${name} / ${kind} / ${seed}`)
          const counted = known ? unknownCarryOvers(name, o.carryOvers) : o.carryOvers
          cell.known += o.carryOvers.length - counted.length
          tally(cell, seed, rec(name).intended.size, { ...o, carryOvers: counted })
        }
        if (process.env.MAIL_SWIPE_STRESS_OUT) writeFileSync(process.env.MAIL_SWIPE_STRESS_OUT, JSON.stringify(table, null, 1))
        expect(cell.carryOvers).toBe(0)
      })
})
