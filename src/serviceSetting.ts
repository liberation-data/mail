import { useEffect, useSyncExternalStore } from 'react'

/*
 * Settings the Mail service keeps, as every switch for them shows them: one value for the page, however many copies are
 * open (Settings over the first look, firstLook.tsx). It is what the service last said, with the changes it hasn't
 * answered yet laid over it. So a switch stays as pressed while it is asked, one refused goes back to what is kept,
 * and no copy says other than another. An error may also come of a change that was kept, its answer lost: the service is
 * then asked what it has, until it says (#561).
 */
export interface ServiceSetting<T extends object> {
  /** As it is to be shown; null while the service is asked, or when it has none. Asked again each time one comes up. */
  readonly use: () => T | null
  /** Shows [change] at once and has the service keep it. Gives an error in words, or null. */
  readonly save: (change: Partial<T>) => Promise<string | null>
  /** Tells [told] each time what is to be shown is known or may have changed, with no copy open too: for what else in the page follows it. */
  readonly watch: (told: (value: T) => void) => void
}

/** How long until the service is asked again what it has, after a change that failed, in ms: each time it can't be, the next, and then the last. */
const AGAIN = [1000, 2000, 5000, 15_000]

/** [ask]: null when there is none; it throws when it couldn't be asked, and what was known stays. [put]: as it then is, or an error in words; it never throws. [found]: told what it last said and what it says now, the same or not, each time it is asked and has one. */
export function serviceSetting<T extends object>(ask: () => Promise<T | null>, put: (change: Partial<T>) => Promise<T | null | string>, found?: (before: T, now: T) => void): ServiceSetting<T> {
  let said: T | null = null
  let unanswered: readonly Partial<T>[] = []
  let shown: T | null = null
  // How many changes have been answered: what was asked before one was may be from before the change.
  let changes = 0
  // Changes go one at a time, in the order made, so each answer is the whole of what is then kept.
  let last: Promise<unknown> = Promise.resolve()
  const listeners = new Set<() => void>()
  const draw = () => {
    shown = said && Object.assign({}, said, ...unanswered)
    for (const l of listeners) l()
  }
  /** False when the service couldn't be asked: it is starting, or away. */
  const refresh = async (): Promise<boolean> => {
    const at = changes
    try {
      const value = await ask()
      // A change made meanwhile has an answer of its own.
      if (at !== changes || unanswered.length) return true
      const before = said
      said = value
      if (before && value) found?.(before, value)
      draw()
      return true
    } catch {
      return false
    }
  }
  /** After a change that failed: what the service has, asked until it says, or until another change is made, whose answer says it. */
  const settle = async () => {
    const at = changes
    for (let i = 0; at === changes && !unanswered.length && !(await refresh()); i++) await new Promise(done => setTimeout(done, AGAIN[Math.min(i, AGAIN.length - 1)]))
  }
  return {
    use() {
      useEffect(() => void refresh(), [])
      return useSyncExternalStore(
        l => {
          listeners.add(l)
          return () => listeners.delete(l)
        },
        () => shown,
      )
    },
    async save(change) {
      // At once when none is going: the page may be about to go, and the change with it.
      const sent = unanswered.length ? last.then(() => put(change)) : put(change)
      last = sent
      unanswered = [...unanswered, change]
      draw()
      const res = await sent
      changes++
      unanswered = unanswered.filter(c => c !== change)
      if (typeof res !== 'string') said = res
      draw()
      if (typeof res !== 'string') return null
      void settle()
      return res
    },
    watch(told) {
      listeners.add(() => shown && told(shown))
    },
  }
}
