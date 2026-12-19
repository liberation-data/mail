/*
 * Which conversation is selected, worked out from the list rather than stored beside it.
 *
 * The window keeps only an anchor: the conversation last chosen, which list that was, and, just after the person took
 * it out of that list, the conversation to go on to; or that the person has just opened a list. Each render the
 * selection is derived from the list as it is now:
 *
 * 1. the anchor's conversation, if the list still has it, wherever it moved (new mail above never takes its place);
 * 2. else, in the anchor's own list, the one to go on to, if the person's own Trash, Archive or Move took the chosen
 *    one out (`anchorLeaving`): the one that was below it, as in Apple Mail (or above, when it was the last);
 * 3. else, in the anchor's own list, its first row, if the person has just opened that list (`opening`: a place from
 *    the sidebar or a shortcut, the window starting) and its rows are here (not while its first page is to come);
 * 4. else, in a place the window came back to from a search, what was selected there before it, by rules 1 and 2;
 * 5. else nothing.
 *
 * A search keeps the anchor of the place it began in (`behind`), as it was: a conversation chosen in the search, if that
 * place has it, is selected on leaving; otherwise what was selected before. When the person took that one out, before
 * the search or in it (`leavingBehind`), it is the row that took its place. Coming back is not choosing: the window
 * marks nothing read that it selects again so (`cameBack`).
 *
 * Mail opening where it was left (whereLeft.ts) is no opening of a list here: the window anchors on the message left
 * there once it has come, or on nothing, and never picks a first row.
 *
 * Only the person's own act starts a list on its first row: `opening` is called from the event handlers that open a
 * place, never from an effect reacting to the list. A list opened filtered to unread, or a search, starts with
 * nothing (Apple Mail: the filter reads nothing for you; each keystroke is a new search whose top hit would be read).
 * Every other change of list (typing a search, Escape, Unread Only, an account signing out) is the
 * window's, not an opening, so it picks nothing: a conversation that left for another reason (archived on another
 * device, read elsewhere while Unread Only is on) is never replaced by another, which reading would mark read unasked
 * (issue #36).
 *
 * The window settles the anchor after each render (`settled`), so each of rules 2 and 3 is used once at most: a first
 * row picked becomes the chosen one, by id, so mail arriving above it later doesn't move the selection; a list opened
 * empty is opened, so mail arriving later isn't picked; the conversation to go on to is let go once the chosen one
 * turns out to have stayed (Flag outside Flagged, a change refused); and a list the window went to on its own becomes
 * the anchor's list with neither.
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
  /** The person has just opened `list`: its first row is chosen once its rows are here (rule 3). */
  readonly first: boolean
  /** In a search: the anchor of the place it began in, to come back to (rule 4). Null in a place. */
  readonly behind: Anchor | null
}

/** Names a list, so a change of mailbox or search reads as a new list and a removal does not. Unread Only does not filter a search. */
export const listKey = (place: string, query: string, scope: string, unreadOnly: boolean): string =>
  query.trim() ? `search:${query.trim()}:${scope}` : `place:${place}:${unreadOnly}`

const isSearch = (list: string) => list.startsWith('search:')

/** A list filtered to unread, or a search: opening it picks no first row (see the header). */
const startsEmpty = (list: string) => isSearch(list) || (list.startsWith('place:') && list.endsWith(':true'))

/**
 * Whether a place's rows are still to come (`pending` below): with real mail, until its first page has come, whatever
 * other places' pages brought into it meanwhile (Flagged's or Media's hold Inbox conversations: issue #37), and while
 * an account's place shows none of the mail the service counts in it. Never for a search or a list filtered to unread,
 * which pick no first row.
 */
export const rowsPending = (o: { loaded: boolean; rows: number; total: number | null; searching: boolean; unreadOnly: boolean }): boolean =>
  !o.searching && !o.unreadOnly && (!o.loaded || (o.rows === 0 && o.total !== 0))

/** What goes on being selected in `list`: the chosen one, or, as a search begins, the one gone on to from it (rule 2). */
const goingOn = (anchor: Anchor, list: string): string | null => (isSearch(list) && !isSearch(anchor.list) ? (anchor.next ?? anchor.id) : anchor.id)

/** `pending`: the list's rows are still to come (a place's first page): no first row yet. */
export function selectedIn(ids: readonly string[], anchor: Anchor, list: string, pending = false): string | null {
  const id = goingOn(anchor, list)
  if (id && ids.includes(id)) return id
  if (anchor.list !== list) return anchor.behind?.list === list ? selectedIn(ids, anchor.behind, list) : null
  if (anchor.next) return ids.includes(anchor.next) ? anchor.next : null
  return anchor.first && !pending ? (ids[0] ?? null) : null
}

/** An anchor on `id`, chosen in this list. */
export const anchorOn = (id: string | null, list: string): Anchor => ({ id, list, next: null, first: false, behind: null })

/** The anchor of the place behind `list`, a search: the one it began in. Null when `list` is a place. */
const behindOf = (anchor: Anchor, list: string): Anchor | null => (!isSearch(list) ? null : isSearch(anchor.list) ? anchor.behind : { ...anchor, first: false })

/** The anchor for the person choosing `id` in `list`: in a search, the place behind it keeps what was selected there. */
export const choosing = (anchor: Anchor, id: string | null, list: string): Anchor => ({ ...anchorOn(id, list), behind: behindOf(anchor, list) })

/** Whether the window, showing `list`, has just come back to it from a search: what it selects then isn't chosen, so not read. */
export const cameBack = (anchor: Anchor, list: string): boolean => isSearch(anchor.list) && !isSearch(list)

/** Nothing chosen, in no list: what the window opens `opening` from. */
export const unchosen: Anchor = anchorOn(null, '')

/**
 * The anchor for the person opening `list` (a place from the sidebar or a shortcut; the window starting): the chosen
 * conversation stays selected if the list has it, else its first row is chosen once its rows are here; none in a
 * list filtered to unread, or a search. Only for the person's own act, never in an effect; the same anchor when
 * `list` is already its list.
 */
export const opening = (anchor: Anchor, list: string): Anchor =>
  anchor.list === list ? anchor : { ...anchorOn(anchor.id, list), first: !startsEmpty(list) }

/**
 * The anchor for the person taking what is selected out of this list (Trash, Archive, Move, Unflag in Flagged): on
 * it, with the conversation below it to go on to (above it, when it's the last). It may have been chosen in another
 * list (Trash after turning Unread Only off). Unchanged when nothing is selected.
 */
export function anchorLeaving(ids: readonly string[], anchor: Anchor, list: string): Anchor {
  const id = selectedIn(ids, anchor, list)
  if (!id) return anchor
  const at = ids.indexOf(id)
  return { ...choosing(anchor, id, list), next: ids[at + 1] ?? ids[at - 1] ?? null }
}

/**
 * The anchor for the person taking a conversation out while searching: when the place behind, whose rows are `ids`,
 * has it selected (`taken`, its row there), that place has the one below to go on to, as if it were taken out there.
 */
export const leavingBehind = (ids: readonly string[], anchor: Anchor, taken: string | undefined): Anchor =>
  taken !== undefined && anchor.behind && selectedIn(ids, anchor.behind, anchor.behind.list) === taken
    ? { ...anchor, behind: anchorLeaving(ids, anchor.behind, anchor.behind.list) }
    : anchor

/**
 * The anchor once a render has shown its selection: a list the window went to on its own becomes the anchor's list,
 * on the same conversation, opened by no one (so nothing is picked there, now or as mail arrives); a first row picked
 * becomes the chosen one, and a list opened empty stays empty (Inbox Zero overnight, issue #36), once its rows are no
 * longer to come (`pending`); and the conversation to go on to is let go when the chosen one is still here. A search
 * begun keeps the place's anchor behind it, goes on from what was selected there, and settles it by the place's rows,
 * `behind`; one left gives it back, unless the place has the conversation chosen in the search. The same anchor when
 * nothing changes.
 */
export function settled(ids: readonly string[], anchor: Anchor, list: string, pending = false, behind: readonly string[] = []): Anchor {
  if (anchor.list !== list) {
    const { id, behind: before } = anchor
    if (before?.list === list && (id === null || !ids.includes(id) || selectedIn(ids, before, list) === id)) return settled(ids, before, list)
    return choosing(anchor, goingOn(anchor, list), list)
  }
  if (anchor.behind) {
    const place = settled(behind, anchor.behind, anchor.behind.list)
    if (place !== anchor.behind) return { ...anchor, behind: place }
  }
  if (anchor.first) return pending ? anchor : anchorOn(selectedIn(ids, anchor, list) ?? anchor.id, list)
  return anchor.next && anchor.id !== null && ids.includes(anchor.id) ? choosing(anchor, anchor.id, list) : anchor
}

/** A place in the sidebar: every account's (`inbox`), or one account's (`inbox|ada@example.org`). */
export const placeId = (view: string, account: string | null): string => (account ? `${view}|${account}` : view)
/** The place a `placeId` names; split at the first '|' only, as an address may hold one. */
export function placeOfId(id: string): { view: string; account: string | null } {
  const bar = id.indexOf('|')
  return bar < 0 ? { view: id, account: null } : { view: id.slice(0, bar), account: id.slice(bar + 1) }
}
