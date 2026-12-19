import { describe, expect, it } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { THREADS } from './data'
import type { Thread } from './data'
import { MessageList } from './list'
import { listRows, orderFrom, rowStep, shownRow, TOP_ROW } from './rows'
import { anchorOn, listKey, selectedIn, settled } from './selection'
import { filesIn } from './others'

/* Issue #44: a search's Top hits above every result, one conversation in both sections as two rows. */

const [a, b, c, d] = THREADS as [Thread, Thread, Thread, Thread]
const results = [a, b, c, d]
const top = [c, a]
const rows = listRows(results, top)
const keys = rows.map(r => r.key)

const render = (selected: string | null, selectedRow: string | null = null, topHits: readonly Thread[] = top) =>
  renderToStaticMarkup(
    <MessageList
      threads={results}
      top={topHits}
      selected={selected}
      selectedRow={selectedRow}
      onSelect={() => {}}
      actions={() => ({ leading: { label: 'Flag', run: () => {} }, trailing: { label: 'Trash', run: () => {} } }) as never}
      label="Search results"
      onDelete={() => {}}
      empty={<p>Nothing matches.</p>}
    />,
  )

describe('a search’s Top hits and results', () => {
  it('lists the Top hits, then every result, each row with its own key', () => {
    expect(keys).toEqual([TOP_ROW + c.id, TOP_ROW + a.id, a.id, b.id, c.id, d.id])
    expect(new Set(keys).size).toBe(keys.length)
  })

  it('shows one row selected, the one chosen, though the conversation is in both sections', () => {
    expect(shownRow(rows, a.id, a.id)).toBe(a.id)
    expect(shownRow(rows, a.id, TOP_ROW + a.id)).toBe(TOP_ROW + a.id)
    const out = render(a.id, TOP_ROW + a.id)
    expect(out.match(/aria-selected="true"/g)).toHaveLength(1)
    expect(out).toContain(`id="row-${TOP_ROW}${a.id}" data-thread="${a.id}" role="option" aria-selected="true"`)
    expect(out).toContain(`aria-activedescendant="row-${TOP_ROW}${a.id}"`)
  })

  it('a conversation chosen elsewhere (the answer card) shows in its first row; one taken out keeps to its section', () => {
    expect(shownRow(rows, c.id)).toBe(TOP_ROW + c.id)
    // The Top hit chosen left; the next one to show is a's, which stays in Top hits.
    expect(shownRow(rows, a.id, TOP_ROW + c.id)).toBe(TOP_ROW + a.id)
    // A result chosen left; c, the next, shows in the results, not jumping up to Top hits.
    expect(shownRow(rows, c.id, b.id)).toBe(c.id)
    expect(shownRow(rows, null, a.id)).toBeNull()
    expect(shownRow(rows, 'gone', a.id)).toBeNull()
  })

  it('↓ and ↑ go through the Top hits into the results, each row once; Home and End go to the ends', () => {
    const walk: string[] = []
    let at: string | null = null
    for (let i = 0; i < keys.length + 1; i++) {
      at = rowStep(rows, at, 1)!.key
      walk.push(at)
    }
    expect(walk).toEqual([...keys, d.id])
    expect(rowStep(rows, TOP_ROW + a.id, 1)!.key).toBe(a.id)
    expect(rowStep(rows, a.id, -1)!.key).toBe(TOP_ROW + a.id)
    expect(rowStep(rows, keys[0]!, -1)!.key).toBe(keys[0])
    expect(rowStep(rows, d.id, 'start')!.key).toBe(TOP_ROW + c.id)
    expect(rowStep(rows, null, 'end')!.key).toBe(d.id)
  })

  it('a search still picks no row by itself: the selection model is the conversations’, Top hits aside', () => {
    const list = listKey('inbox', 'zhao', 'all', false)
    const ids = results.map(t => t.id)
    const anchor = settled(ids, anchorOn(null, ''), list)
    expect(selectedIn(ids, anchor, list)).toBeNull()
    expect(render(null)).not.toContain('aria-selected="true"')
  })

  it('heads the two sections in Desk’s list section style, and has no headings without Top hits', () => {
    const out = render(null)
    expect(out).toContain('role="group" aria-labelledby="list-section-top"')
    expect(out).toContain('class="desk-sidebar-heading list-section-heading">Top hits<')
    expect(out).toContain('>All results<')
    const plain = render(null, null, [])
    expect(plain).not.toContain('Top hits')
    expect(plain).not.toContain('role="group"')
    expect(plain.match(/role="option"/g)).toHaveLength(results.length)
  })
})

describe('the conversation below one taken out', () => {
  it('is picked in the swiped row’s own section, whichever copy is selected', () => {
    // a is in both sections; swiping its Top hit goes on through Top hits, its result through the results.
    expect(orderFrom(rows, results, TOP_ROW + a.id)).toEqual([c.id, a.id, b.id, d.id])
    expect(orderFrom(rows, results, a.id)).toEqual(results.map(t => t.id))
    expect(orderFrom(rows, results, null)).toEqual(results.map(t => t.id))
  })

  it('reaches the swipe: each row hands its own key to its actions', () => {
    const seen: string[] = []
    renderToStaticMarkup(
      <MessageList threads={results} top={top} selected={a.id} selectedRow={a.id} onSelect={() => {}}
        actions={(_t, row) => (seen.push(row), { leading: { label: 'Flag', run: () => {} }, trailing: { label: 'Trash', run: () => {} } }) as never}
        label="Search results" onDelete={() => {}} empty={<p />} />,
    )
    expect(seen).toEqual(keys)
  })
})

describe('a search’s Media', () => {
  it('lists files newest first, equal times in the results’ order', () => {
    const files = filesIn(THREADS)
    for (let i = 1; i < files.length; i++) expect(files[i - 1]!.at >= files[i]!.at).toBe(true)
    const reversed = filesIn([...THREADS].reverse())
    expect(reversed.map(f => f.at)).toEqual(files.map(f => f.at))
  })
})
