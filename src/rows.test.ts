import { describe, expect, it } from 'vitest'
import type { Thread } from './data'
import { listRows, noRow, orderFrom, rowHint, rowMemo, rowStep, shownRow, TOP_ROW } from './rows'
import type { RowMemo } from './rows'
import { anchorLeaving, anchorOn, listKey, selectedIn, settled } from './selection'
import type { Anchor } from './selection'

/*
 * Which row shows the selection after each thing the person does, in a search with Top hits (issue #44). `Win` drives
 * rows.ts and selection.ts as mailWindow.tsx does: a row chosen → `anchorOn` + `open`; Trash, Archive or Flag from a
 * row → `anchorLeaving(orderFrom(…))` + `leave`; a place opened → `place`; after each, `settled`.
 */

const T = (id: string) => ({ id }) as Thread
const top = (k: string) => TOP_ROW + k

class Win {
  list = listKey('inbox', 'zhao', 'all', false)
  anchor: Anchor = anchorOn(null, this.list)
  memo: RowMemo = noRow
  constructor(
    public results: string[],
    public tops: string[],
  ) {}

  rows = () => listRows(this.results.map(T), this.tops.map(T))
  selected = () => selectedIn(this.results, this.anchor, this.list)
  shown = () => shownRow(this.rows(), this.selected(), rowHint(this.memo, this.selected()))
  private settle() {
    this.anchor = settled(this.results, this.anchor, this.list)
  }

  /** A row clicked (or the answer card: no row). */
  open(id: string, row: string | null) {
    this.anchor = anchorOn(id, this.list)
    this.memo = rowMemo(this.memo, { kind: 'open', row })
    this.settle()
  }
  click(row: string) {
    this.open(row.startsWith(TOP_ROW) ? row.slice(TOP_ROW.length) : row, row)
  }
  /** ↓ / ↑ in the list, or Next / Previous message. */
  key(by: number) {
    const next = rowStep(this.rows(), this.shown(), by)
    if (next) this.open(next.thread.id, next.key)
  }
  /** ↓ from the search field: the first row, when nothing is selected. */
  down() {
    const first = this.rows()[0]
    if (!this.selected() && first) this.open(first.thread.id, first.key)
  }
  /** Trash (or Flag, `stays`) from a row; the window's `leaving` acts only on the selected conversation. */
  act(row: string, stays = false) {
    const id = row.startsWith(TOP_ROW) ? row.slice(TOP_ROW.length) : row
    if (id === this.selected()) {
      this.anchor = anchorLeaving(orderFrom(this.rows(), this.results.map(T), row), this.anchor, this.list)
      this.memo = rowMemo(this.memo, { kind: 'leave', row })
    }
    if (!stays) this.change(this.results.filter(x => x !== id), this.tops.filter(x => x !== id))
    else this.settle()
  }
  /** The results change: new mail, a removal elsewhere, Top hits worked out anew, Undo. */
  change(results: string[], tops = this.tops) {
    this.results = results
    this.tops = tops
    this.settle()
  }
  /** A place opened and the search typed again: the list is a new one, and the selection kept if it is in it. */
  place() {
    this.memo = rowMemo(this.memo, { kind: 'place' })
  }
}

type Step = (w: Win) => void
const cases: [name: string, results: string[], tops: string[], steps: Step[], selected: string | null, shown: string | null][] = [
  ['a search picks nothing', ['a', 'b', 'c', 'd'], ['c', 'a'], [], null, null],
  ['…nor as its results change', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.change(['e', 'a', 'b', 'c', 'd'], ['e'])], null, null],
  ['both copies: the Top hit chosen shows selected', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('a'))], 'a', top('a')],
  ['both copies: the result chosen shows selected', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click('a')], 'a', 'a'],
  ['chosen outside the list (answer card): its first row', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.open('c', null)], 'c', top('c')],
  ['↓ from the search field: the first Top hit', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.down()], 'c', top('c')],
  ['↓ from the last Top hit: the results’ first row, though the same conversation', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('a')), w => w.key(1)], 'a', 'a'],
  ['…and ↓ again: the next result', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('a')), w => w.key(1), w => w.key(1)], 'b', 'b'],
  ['↑ from the first result: the last Top hit', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click('a'), w => w.key(-1)], 'a', top('a')],
  ['Trash a Top hit: the next Top hit, in Top hits', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click(top('a')), w => w.act(top('a'))], 'c', top('c')],
  ['Trash the last Top hit: the first result not among them', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('a')), w => w.act(top('a'))], 'b', 'b'],
  ['Trash a result: the next result, not its Top hit copy', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click('b'), w => w.act('b')], 'c', 'c'],
  ['acted-on copy, not the shown one: Top hit shown, result swiped', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click(top('a')), w => w.act('a')], 'b', 'b'],
  ['acted-on copy, not the shown one: result shown, Top hit swiped', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click('a'), w => w.act(top('a'))], 'c', top('c')],
  ['another conversation swiped: the selection stays, in its row', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click(top('c')), w => w.act('a')], 'c', top('c')],
  ['Flag from the other copy, the conversation staying: the row chosen still shows', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click(top('a')), w => w.act('a', true)], 'a', top('a')],
  ['Undo after a Trash from the other copy: back on it, in the row chosen', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click('a'), w => w.act(top('a')), w => w.change(['a', 'b', 'c', 'd'], ['a', 'c'])], 'a', 'a'],
  ['the last result taken out: the one above', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click('d'), w => w.act('d')], 'c', 'c'],
  ['the only row taken out: nothing', ['a'], [], [w => w.click('a'), w => w.act('a')], null, null],
  ['a Top hit dropping out: the conversation shows in the results', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('c')), w => w.change(['a', 'b', 'c', 'd'], [])], 'c', 'c'],
  ['…and back among Top hits: there again', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click(top('c')), w => w.change(['a', 'b', 'c', 'd'], []), w => w.change(['a', 'b', 'c', 'd'], ['c'])], 'c', top('c')],
  ['new mail mid-search, a new Top hit above: the row chosen stays', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click('b'), w => w.change(['e', 'a', 'b', 'c', 'd'], ['e', 'b'])], 'b', 'b'],
  ['new mail mid-search after a Trash: shown in the acted-on row’s section', ['a', 'b', 'c', 'd'], ['a', 'c'], [w => w.click(top('a')), w => w.act(top('a')), w => w.change(['e', 'b', 'c', 'd'], ['e', 'c'])], 'c', top('c')],
  ['a place opened forgets the row: the conversation shows in its first row', ['a', 'b', 'c', 'd'], ['c', 'a'], [w => w.click('a'), w => w.place()], 'a', top('a')],
]

describe('the row shown selected', () => {
  it.each(cases)('%s', (_name, results, tops, steps, selected, shown) => {
    const w = new Win(results, tops)
    for (const s of steps) s(w)
    expect(w.selected()).toBe(selected)
    expect(w.shown()).toBe(shown)
    // Only one row shows selected, and only a row holding the selected conversation.
    if (shown) expect(w.rows().find(r => r.key === shown)?.thread.id).toBe(selected)
  })
})

describe('rowMemo', () => {
  it('a choice sets the row and forgets an action; an action keeps the choice; a place forgets both', () => {
    const m = rowMemo(noRow, { kind: 'open', row: top('a') })
    expect(m).toEqual({ chosen: top('a'), acted: null })
    const left = rowMemo(m, { kind: 'leave', row: 'a' })
    expect(left).toEqual({ chosen: top('a'), acted: 'a' })
    expect(rowMemo(left, { kind: 'open', row: null })).toEqual(noRow)
    expect(rowMemo(left, { kind: 'place' })).toEqual(noRow)
  })

  it('rowHint: the acted-on row once the selection has gone on from it, else the chosen one', () => {
    const left = { chosen: top('a'), acted: 'a' }
    expect(rowHint(left, 'a')).toBe(top('a'))
    expect(rowHint(left, 'b')).toBe('a')
    expect(rowHint({ chosen: 'a', acted: top('a') }, 'c')).toBe(top('a'))
    expect(rowHint(noRow, 'a')).toBeNull()
  })
})
