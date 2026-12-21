import { useSyncExternalStore } from 'react'

/*
 * Which Compose windows show their Bcc field (#254), by window id: View › Show Bcc field is ticked while the window in
 * front shows it. Each window's own, as it opens: shown when its message has Bcc people, else hidden until asked for.
 * Not a setting, so nothing is kept: a new message starts without it, as each draft keeps whom it holds.
 */
const shown = new Set<string>()
const listeners = new Set<() => void>()
let version = 0

/** Whether the Compose window [id] shows its Bcc field. */
export const bccFieldShown = (id: string | null | undefined): boolean => Boolean(id && shown.has(id))

/** The Compose window [id] shows its Bcc field, or no longer does (or has closed: [on] false). */
export function setBccFieldShown(id: string, on: boolean): void {
  if (on === shown.has(id)) return
  if (on) shown.add(id)
  else shown.delete(id)
  version++
  for (const l of listeners) l()
}

/** Drawn again as any window's Bcc field shows or hides: a Mac's menu bar is told its tick that way. */
export const useBccFields = (): number =>
  useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    () => version,
    () => version,
  )
