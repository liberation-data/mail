/**
 * An unread list keeps what is read in it until it is left (#466), as Apple Mail does: every row that was unread while
 * the list showed it, however it was read (opened, Mark as read, on another device), so no row moves under the pointer.
 * Only being read: one moved to another mailbox leaves at once, and is back in the list if that is undone.
 */
import { useState } from 'react'
import type { Thread } from './data'
import { rowThreads } from './store'

interface Held {
  readonly list: string | null
  readonly ids: ReadonlySet<string>
}
const NONE: ReadonlySet<string> = new Set()

/** What is held once the unread list named [list] has shown [rows]; the same object when nothing is new. */
export function holding(was: Held, list: string | null, rows: readonly Thread[]): Held {
  if (list === null) return was.list === null ? was : { list, ids: NONE }
  const ids = was.list === list ? was.ids : NONE
  const more = rows.filter(t => t.unread).flatMap(t => rowThreads(t).filter(id => !ids.has(id)))
  return was.list === list && more.length === 0 ? was : { list, ids: new Set([...ids, ...more]) }
}

/**
 * The threads that stay in the unread list named [list] (null: what is shown isn't one), and what to tell of its rows
 * each time they are drawn (a layout effect). Another name, or null, lets go of them: come back to, the list starts
 * again with what is unread.
 */
export function useUnreadStays(list: string | null): readonly [ReadonlySet<string>, (rows: readonly Thread[]) => void] {
  const [held, setHeld] = useState<Held>({ list: null, ids: NONE })
  return [held.list === list ? held.ids : NONE, rows => setHeld(was => holding(was, list, rows))]
}
