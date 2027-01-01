/*
 * Where Mail was left: the place (its account in it) and the message selected there, for the window to open at (#74).
 * Ids only, in the page's storage on this computer, written as they change by the Mail window (never a search's own)
 * and read as Mail starts, by the window and by the first load (source.ts).
 */
import { placeOfId } from './selection'

const KEY = 'mail.whereLeft'

export interface WhereLeft {
  /** The place, as the sidebar names it (selection.ts, `placeId`), or 'outbox'. */
  readonly place: string
  /** The threads of the row selected there: by thread, as a row's own id changes when another joins it. None: nothing. */
  readonly threads: readonly string[]
}

/** Where Mail was left; null when nothing is kept (or nothing that can be read). */
export function whereLeft(): WhereLeft | null {
  try {
    const kept = JSON.parse(localStorage.getItem(KEY) ?? 'null') as Partial<WhereLeft> | null
    if (typeof kept?.place !== 'string' || !Array.isArray(kept.threads)) return null
    return { place: kept.place, threads: kept.threads.filter(id => typeof id === 'string') }
  } catch {
    return null
  }
}

let sinceStart = false
/** Whether it was kept since this page started, not by the Mail before: its message was in the list then, so it is here. */
export const keptSinceStart = (): boolean => sinceStart

export function keepWhereLeft(left: WhereLeft): void {
  sinceStart = true
  try {
    localStorage.setItem(KEY, JSON.stringify(left))
  } catch {
    // Storage refused: Mail opens at the Inbox next time.
  }
}

/** Forgets where Mail was left when it names the account [id] (`gmail:ada@example.org`), called one of [names], or whatever it names. */
export function forgetWhereLeft(id?: string, names: readonly string[] = id ? [id.slice(id.indexOf(':') + 1)] : []): void {
  const left = whereLeft()
  if (id !== undefined && left) {
    const of = placeOfId(left.place).account?.toLowerCase()
    if (!names.some(n => n.toLowerCase() === of) && !left.threads.some(t => t.startsWith(`${id}:`))) return
  }
  try {
    localStorage.removeItem(KEY)
  } catch {
    // Storage refused: nothing is kept.
  }
}
