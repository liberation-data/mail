/*
 * What the desktop app's log says of drafts (#489), so a restart from outside can tell from it alone that none was lost:
 * how many Compose windows are open, and at quit how many drafts were saved. Counts only, never a subject, an address
 * or an id (electron/draft-flush.cjs).
 */
import { instancesOf } from '@liberation-data/desk'
import type { Desk } from '@liberation-data/desk'
import type { Draft } from './drafts'

/** Tells `tell` how many Compose windows are open, minimized ones too, at once and as that changes. Returns a stop. */
export function tellComposeWindows(desk: Pick<Desk, 'getState' | 'subscribe'>, tell: (count: number) => void): () => void {
  let told = -1
  const check = () => {
    const open = instancesOf(desk.getState(), 'compose').length
    if (open === told) return
    told = open
    tell(open)
  }
  check()
  return desk.subscribe(check)
}

/**
 * The answer to the desktop app's flush: the ids of the drafts the service didn't take, kept by the app in `page-copies/`
 * (but those kept nowhere, too large to save or their account signed out of, which the app asks about instead), and how many of the drafts open in Compose it has: not one
 * saved before its account was signed out of, which the service erased then.
 */
export function flushAnswer(items: readonly Pick<Draft, 'id' | 'open'>[], unsaved: readonly string[], keptNowhere: (id: string) => boolean): { unsaved: string[]; saved: number } {
  const notSaved = new Set(unsaved)
  return { unsaved: unsaved.filter(id => !keptNowhere(id)), saved: items.filter(d => d.open && !notSaved.has(d.id) && !keptNowhere(d.id)).length }
}
