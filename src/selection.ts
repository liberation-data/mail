/*
 * Which conversation is selected, worked out from the list rather than stored beside it.
 *
 * The window keeps only an anchor: the conversation last chosen, which list that was, and, just after the person took
 * it out of that list, the conversation to go on to. Each render the selection is derived from the list as it is now:
 *
 * 1. the anchor's conversation, if the list still has it, wherever it moved (new mail above never takes its place);
 * 2. else, in the same list, the one to go on to, if the person's own Trash, Archive or Move took the chosen one out
 *    (`anchorLeaving`): the one that was below it, as in Apple Mail (or above, when it was the last);
 * 3. else, in a different place the person opened (another mailbox, the window just opened: `unchosen`), the first
 *    row once its rows are here (not while its first page is still to come: `pending`); but a list filtered to unread
 *    mail starts with nothing, and so does turning the filter off, so the filter never reads a message for you (Apple
 *    Mail); and a search starts with nothing, as every keystroke is a new search whose top hit would be read: the
 *    person chooses a result (a click, or ↓ from the search field);
 * 4. else nothing: a conversation that left for another reason (archived on another device, read elsewhere while
 *    Unread Only is on) is never replaced by another, which reading would mark read unasked (issue #36); nor is a
 *    first row picked in a list the window went to on its own (`switchedTo`: an account signing out).
 *
 * The window settles the anchor after each render (`settled`): a first row picked by rule 3 becomes the chosen one,
 * so mail arriving above it later doesn't move the selection; a list opened with nothing selected becomes the
 * anchor's list, so mail arriving in it later isn't picked either; and the conversation to go on to is let go once
 * the chosen one turns out to have stayed (Flag outside Flagged, a change refused), so it is used once at most.
 *
 * So a selection outside the list cannot happen, and Undo, which puts a conversation back, selects it again.
 */

export interface Anchor {
  /** The conversation last chosen; null for none yet. */
  readonly id: string | null
  /** Which list it was chosen in: see `listKey`; '' for none. */
  readonly list: string
  /** The person is taking `id` out of the list: the conversation to select once it's gone (rule 2). */
  readonly next: string | null
}

/** Nothing chosen yet: the window starts on the first row of its place (rule 3); a search window, on nothing. */
export const unchosen: Anchor = { id: null, list: '', next: null }

/** Names a list, so a change of mailbox or search reads as a new list and a removal does not. Unread Only does not filter a search. */
export const listKey = (place: string, query: string, scope: string, unreadOnly: boolean): string =>
  query.trim() ? `search:${query.trim()}:${scope}` : `place:${place}:${unreadOnly}`

const unreadOnlyList = (list: string) => list.startsWith('place:') && list.endsWith(':true')
/** A search: see `listKey`. */
const searchList = (list: string) => list.startsWith('search:')
/** Two lists of one place that differ only by the unread filter: toggling it picks nothing new. */
const sameplace = (a: string, b: string) => a.startsWith('place:') && b.startsWith('place:') && a.slice(0, a.lastIndexOf(':')) === b.slice(0, b.lastIndexOf(':'))

/** `pending`: the list's rows are still to come (a place's first page, the service's answer to a search): no first row yet. */
export function selectedIn(ids: readonly string[], anchor: Anchor, list: string, pending = false): string | null {
  if (anchor.id && ids.includes(anchor.id)) return anchor.id
  if (!ids.length) return null
  if (anchor.list === list) return anchor.next && ids.includes(anchor.next) ? anchor.next : null
  return pending || searchList(list) || unreadOnlyList(list) || sameplace(anchor.list, list) ? null : ids[0]!
}

/** An anchor on `id`, chosen in this list. */
export const anchorOn = (id: string | null, list: string): Anchor => ({ id, list, next: null })

/**
 * The anchor once the window has gone to `list` on its own (to every account's, as an account signs out): not a
 * list the person opened, so no first row is picked (rule 4); the chosen conversation stays selected if it's there.
 */
export const switchedTo = (anchor: Anchor, list: string): Anchor => anchorOn(anchor.id, list)

/**
 * The anchor for the person taking what is selected out of this list (Trash, Archive, Move, Unflag in Flagged): on
 * it, with the conversation below it to go on to (above it, when it's the last). It may have been chosen in another
 * list (Trash after turning Unread Only off). Unchanged when nothing is selected.
 */
export function anchorLeaving(ids: readonly string[], anchor: Anchor, list: string): Anchor {
  const id = selectedIn(ids, anchor, list)
  if (!id) return anchor
  const at = ids.indexOf(id)
  return { id, list, next: ids[at + 1] ?? ids[at - 1] ?? null }
}

/**
 * The anchor once a render has shown its selection: a selection rule 3 picked becomes the chosen one, in this list;
 * a list opened with nothing selected (empty, or filtered to unread) becomes the anchor's list, so mail arriving in it
 * later is not a first row picked (Inbox Zero overnight, issue #36), nor is turning Unread Only off; and the
 * conversation to go on to is let go when the chosen one is still here. Nothing while the list's rows are still to
 * come (`pending`). The same anchor when nothing changes.
 */
export function settled(ids: readonly string[], anchor: Anchor, list: string, pending = false): Anchor {
  if (pending) return anchor
  const present = anchor.id !== null && ids.includes(anchor.id)
  if (anchor.list !== list) return anchorOn(selectedIn(ids, anchor, list) ?? anchor.id, list)
  return anchor.next && present ? anchorOn(anchor.id, list) : anchor
}

/** A place in the sidebar: every account's (`inbox`), or one account's (`inbox|ada@example.org`). */
export const placeId = (view: string, account: string | null): string => (account ? `${view}|${account}` : view)
/** The place a `placeId` names; split at the first '|' only, as an address may hold one. */
export function placeOfId(id: string): { view: string; account: string | null } {
  const bar = id.indexOf('|')
  return bar < 0 ? { view: id, account: null } : { view: id.slice(0, bar), account: id.slice(bar + 1) }
}
