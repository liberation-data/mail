// @vitest-environment happy-dom
import { readFileSync, writeFileSync } from 'node:fs'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { logSwipesTo } from './swipe'
import { rowsAre, rowsBack, stress } from './swipeStress'
import { KINDS, type Labelled, type Outcome, label } from './swipeStrokes'

/*
 * Every swipe recorded on a real Magic Mouse (#397, part of #220), played through real rows as recorded and then with
 * the page held up after each commit and anywhere, its events late, bunched or lost, the frame rate and the hand's
 * speed changed (swipeStress.tsx). A row the person didn't swipe must never move or be removed (a carry-over); a stroke
 * the person committed should still commit (a dead swipe is less bad: they can swipe again).
 *
 * The recordings: src/fixtures/swipe-capture-1/-2.jsonl and src/fixtures/swipe-stress/*.jsonl (records only: times,
 * sizes, row numbers and the log's fixed words). capture-6 was two sessions of the app, so 6a and 6b; capture-28 holds
 * capture-27, the carry-over reported onto "the row above". Those without commits (3, 8, 22, 23, 25b) still must not carry over.
 *
 * The normal run plays each recording once per kind (one seed). MAIL_SWIPE_STRESS=<n> plays n seeds of each and writes
 * the table to MAIL_SWIPE_STRESS_OUT (a JSON file), failing on any carry-over.
 */

const fixture = (path: string) => readFileSync(path, 'utf8')
export const RECORDINGS: Record<string, string> = {
  'capture-1': 'src/fixtures/swipe-capture-1.jsonl',
  'capture-2': 'src/fixtures/swipe-capture-2.jsonl',
  ...Object.fromEntries(['5', '6a', '6b', '7', '24', '28', '3', '8', '22', '23', '25b'].map(n => [`capture-${n}`, `src/fixtures/swipe-stress/capture-${n}.jsonl`])),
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
  it('known carry-overs: capture-2’s 7th commit (#220) and capture-27’s 3rd, “the row above”', () => {
    expect(rec('capture-2').commits.map(c => c.carryOver)).toEqual([false, false, false, false, false, false, true])
    expect(rec('capture-28').commits.map(c => c.carryOver)).toEqual([false, false, true])
  })
  it('every other recorded commit was meant', () => {
    for (const name of Object.keys(RECORDINGS).filter(n => n !== 'capture-2' && n !== 'capture-28')) expect(rec(name).commits.filter(c => c.carryOver), name).toEqual([])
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
 * The fast run's cases that main's swipe gets wrong (#220): each fails as expected, so a change that fixes one says so
 * here and the case moves to the passing ones. Key: "recording / kind".
 */
const KNOWN: Record<string, string> = {
  'capture-2 / stall after commit, lost': 'the glide after the 1st commit, back after a lost stall, draws the next row',
  'capture-2 / everything': 'a glide after a commit draws the next row',
  'capture-24 / none': 'the glide after the 14th commit, back after a 107 ms stall, draws the next row (the app did, recorded)',
  'capture-24 / stall after commit, lost': 'as recorded',
  'capture-24 / everything': 'a glide after a commit draws the next row',
  'capture-28 / none': 'capture-27’s 3rd commit, “the row above”: the 2nd swipe’s glide sends it away',
  'capture-28 / everything': 'the 2nd swipe’s glide draws the row above',
}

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

const STRESS = Number(process.env.MAIL_SWIPE_STRESS ?? 0)
describe.runIf(STRESS > 0)('MAIL_SWIPE_STRESS: every recording, every kind, many seeds', () => {
  const only = process.env.MAIL_SWIPE_STRESS_RECORDINGS?.split(',')
  const kinds = process.env.MAIL_SWIPE_STRESS_KINDS?.split(';') ?? Object.keys(KINDS)
  const table: Record<string, Record<string, Cell>> = {}
  for (const name of Object.keys(RECORDINGS).filter(n => !only || only.includes(n)))
    for (const kind of kinds)
      it(`${name} / ${kind}`, { timeout: 24 * 3600_000 }, () => {
        const cell = ((table[name] ??= {})[kind] = { plays: 0, commits: 0, meant: 0, carryOvers: 0, carryCommits: 0, dead: 0, extra: 0, failing: [] })
        for (let seed = 1; seed <= (kind === 'none' ? 1 : STRESS); seed++) {
          tally(cell, seed, rec(name).intended.size, run(name, kind, seed))
        }
        if (process.env.MAIL_SWIPE_STRESS_OUT) writeFileSync(process.env.MAIL_SWIPE_STRESS_OUT, JSON.stringify(table, null, 1))
        expect(cell.carryOvers).toBe(0)
      })
})
