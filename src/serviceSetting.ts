import { useEffect, useSyncExternalStore } from 'react'

/*
 * Settings the Mail service keeps, as every switch for them shows them: one value for the page, however many copies are
 * open (Settings over the first look, firstLook.tsx). It is what the service last said, with the changes it hasn't
 * answered yet laid over it. So a switch stays as pressed while it is asked, one refused goes back to what is kept,
 * and no copy says other than another.
 */
export interface ServiceSetting<T extends object> {
  /** As it is to be shown; null while the service is asked, or when it has none. Asked again each time one comes up. */
  readonly use: () => T | null
  /** Shows [change] at once and has the service keep it. Gives an error in words, or null. */
  readonly save: (change: Partial<T>) => Promise<string | null>
  /** Tells [told] each time what is to be shown is known or may have changed, with no copy open too: for what else in the page follows it. */
  readonly watch: (told: (value: T) => void) => void
}

/** [ask]: null when there is none; it throws when it couldn't be asked, and what was known stays. [put]: as it then is, or an error in words; it never throws. */
export function serviceSetting<T extends object>(ask: () => Promise<T | null>, put: (change: Partial<T>) => Promise<T | null | string>): ServiceSetting<T> {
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
  const refresh = async () => {
    const at = changes
    try {
      const value = await ask()
      // A change made meanwhile has an answer of its own.
      if (at !== changes || unanswered.length) return
      said = value
      draw()
    } catch {
      // The service is starting, or away: asked again when one next comes up.
    }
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
      return typeof res === 'string' ? res : null
    },
    watch(told) {
      listeners.add(() => shown && told(shown))
    },
  }
}
