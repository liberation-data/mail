import type { Thread } from './data'

/*
 * Which row of the list shows the selected conversation, and which row the keys and actions go on from (issue #44).
 *
 * The selection is a conversation (selection.ts). A search's Top hits are rows of their own though the same
 * conversations are among the results below them too, as in Apple Mail: one conversation can be two rows, and only one
 * of them shows selected. The window keeps a `RowMemo` beside its anchor and changes it only through `rowMemo`; the row
 * shown is worked out each render (`shownRow` of `rowHint`), from the rows as they are now:
 *
 * - a row chosen (a click, ↓ and ↑, Home and End, Next and Previous, ↓ from the search field) is the one shown while
 *   it holds the selected conversation;
 * - a conversation chosen outside the list (the answer card, Media's grid) shows in its first row;
 * - the person taking the selected conversation out from one of its rows (Trash, Archive, Move, Unflag in Flagged):
 *   the one below it in that row's section is selected (`orderFrom`), and shown in that section; if it stays (a Flag in
 *   a search, a change refused), the row chosen before still shows;
 * - the results changing (new mail, a Top hit dropping out) keep the row while it holds the conversation, else its
 *   row in the same section, else its first row;
 * - a place opened (the sidebar, a shortcut, a person's page asking for a thread) forgets the row.
 *
 * None of these picks a conversation by itself: that is selection.ts's, and a search still picks none.
 */

/** A row of the list: a conversation, in its section. */
export interface ListRow {
  readonly key: string
  readonly thread: Thread
}

/** The start of a Top hit's row key; a result's key is its conversation's id. */
export const TOP_ROW = 'top:'

const inTop = (key: string) => key.startsWith(TOP_ROW)
/** The conversation a row key names. */
const threadOfRow = (key: string) => (inTop(key) ? key.slice(TOP_ROW.length) : key)

/** The list's rows in order: the Top hits, then every conversation. */
export const listRows = (threads: readonly Thread[], top: readonly Thread[] = []): ListRow[] => [
  ...top.map(thread => ({ key: TOP_ROW + thread.id, thread })),
  ...threads.map(thread => ({ key: thread.id, thread })),
]

/**
 * Which row shows the selected conversation: the row `chosen` while it holds it; else its row in the section `chosen`
 * was in (a Top hit stays in Top hits, a result in the results); else its first row. Null when nothing is selected or
 * no row holds it.
 */
export function shownRow(rows: readonly ListRow[], selected: string | null, chosen: string | null = null): string | null {
  if (!selected) return null
  const holding = rows.filter(r => r.thread.id === selected)
  const inSection = chosen === null ? undefined : holding.find(r => inTop(r.key) === inTop(chosen))
  return (holding.find(r => r.key === chosen) ?? inSection ?? holding[0])?.key ?? null
}

/**
 * The row `by` rows from `from` (a row key), kept within the list; from none, the first row. `'start'` and `'end'`
 * are Home and End.
 */
export function rowStep(rows: readonly ListRow[], from: string | null, by: number | 'start' | 'end'): ListRow | undefined {
  if (by === 'start') return rows[0]
  if (by === 'end') return rows.at(-1)
  const i = rows.findIndex(r => r.key === from)
  return rows[Math.max(0, Math.min(rows.length - 1, i + by))]
}

/**
 * The conversations in the order the one below a row taken out is chosen from (selection.ts, `anchorLeaving`): for a
 * row in Top hits, the rows as shown (Top hits, then the rest, each conversation once); for a result, `listed`, the
 * results. By the row's own key, not the selected row's: a conversation in both sections can be swiped in either,
 * selected or not.
 */
export const orderFrom = (rows: readonly ListRow[], listed: readonly Thread[], row: string | null): string[] =>
  row !== null && inTop(row) ? [...new Set(rows.map(r => r.thread.id))] : listed.map(t => t.id)

/** The window's memory of rows: the row last chosen, and the row the selected conversation is being taken out from. */
export interface RowMemo {
  /** The row the person last chose; null for one chosen outside the list, or none. */
  readonly chosen: string | null
  /** The row the person took the selected conversation out from, until another is chosen. */
  readonly acted: string | null
}

export const noRow: RowMemo = { chosen: null, acted: null }

/** What the person did, as far as rows go. */
export type RowEvent =
  /** Chose a conversation: in the list, in row `row`; outside it (the answer card, Media's grid), null. */
  | { readonly kind: 'open'; readonly row: string | null }
  /** Is taking the selected conversation out of the list, from row `row` (Trash, Archive, Move, Flag). */
  | { readonly kind: 'leave'; readonly row: string | null }
  /** Opened a place: the sidebar, a shortcut, a person's page asking for a thread. */
  | { readonly kind: 'place' }

/** The memory after an event. The results changing is not an event: `rowHint` and `shownRow` read the rows anew. */
export function rowMemo(memo: RowMemo, event: RowEvent): RowMemo {
  switch (event.kind) {
    case 'open':
      return { chosen: event.row, acted: null }
    case 'leave':
      return { ...memo, acted: event.row }
    case 'place':
      return noRow
  }
}

/**
 * The row to show `selected` by (for `shownRow`): the row acted on once the selection has gone on from its
 * conversation to the one below (shown in that row's section); while it is still selected (a Flag that leaves it in
 * the list, a change refused, Undo), the row chosen.
 */
export const rowHint = (memo: RowMemo, selected: string | null): string | null =>
  memo.acted !== null && threadOfRow(memo.acted) !== selected ? memo.acted : memo.chosen
