/*
 * Which conversation is selected, worked out from the list rather than stored beside it.
 *
 * The window keeps only an anchor: the conversation last chosen, where it sat in the list then, and which
 * list that was. Each render the selection is derived from the list as it is now:
 *
 * 1. the anchor's conversation, if the list still has it;
 * 2. else, in the same list, whatever now sits where it was: after Trash or Archive, the one below,
 *    as in Apple Mail (or the new last row, when the last was removed);
 * 3. else, in a different list (another mailbox, a new search), the first row; but a list filtered to
 *    unread mail starts with nothing, and so does turning the filter off, so the filter never reads a
 *    message for you (Apple Mail);
 * 4. else nothing.
 *
 * So a selection outside the list cannot happen, and Undo, which puts a conversation back, selects it again.
 * The one hand fix: before taking the selected conversation out of the list, move the anchor onto it
 * (`anchorAtSelection`), since it may have been chosen in another list.
 */

export interface Anchor {
  /** The conversation last chosen; null for none yet. */
  readonly id: string | null
  /** Where it was in the list when chosen. */
  readonly index: number
  /** Which list it was chosen in: see `listKey`. */
  readonly list: string
}

/** Names a list, so a change of mailbox or search reads as a new list and a removal does not. Unread Only does not filter a search. */
export const listKey = (place: string, query: string, scope: string, unreadOnly: boolean): string =>
  query.trim() ? `search:${query.trim()}:${scope}` : `place:${place}:${unreadOnly}`

const unreadOnlyList = (list: string) => list.startsWith('place:') && list.endsWith(':true')
/** Two lists of one place that differ only by the unread filter: toggling it picks nothing new. */
const sameplace = (a: string, b: string) => a.startsWith('place:') && b.startsWith('place:') && a.slice(0, a.lastIndexOf(':')) === b.slice(0, b.lastIndexOf(':'))

export function selectedIn(ids: readonly string[], anchor: Anchor, list: string): string | null {
  if (anchor.id && ids.includes(anchor.id)) return anchor.id
  if (!ids.length) return null
  if (anchor.list !== list) return unreadOnlyList(list) || sameplace(anchor.list, list) ? null : ids[0]!
  return ids[Math.min(Math.max(anchor.index, 0), ids.length - 1)]!
}

/** An anchor on `id` in this list. */
export const anchorOn = (ids: readonly string[], id: string | null, list: string): Anchor => ({
  id,
  index: id ? Math.max(0, ids.indexOf(id)) : 0,
  list,
})

/**
 * The anchor moved onto what is selected now, in this list: before a change takes the selected conversation
 * out of a list it was not chosen in (Trash after turning Unread Only off, Unflag in Flagged), so the one
 * below it is selected rather than the first row or nothing. Unchanged when nothing is selected.
 */
export function anchorAtSelection(ids: readonly string[], anchor: Anchor, list: string): Anchor {
  const id = selectedIn(ids, anchor, list)
  return id ? anchorOn(ids, id, list) : anchor
}

/** A place in the sidebar: every account's (`inbox`), or one account's (`inbox|ada@example.org`). */
export const placeId = (view: string, account: string | null): string => (account ? `${view}|${account}` : view)
/** The place a `placeId` names; split at the first '|' only, as an address may hold one. */
export function placeOfId(id: string): { view: string; account: string | null } {
  const bar = id.indexOf('|')
  return bar < 0 ? { view: id, account: null } : { view: id.slice(0, bar), account: id.slice(bar + 1) }
}
