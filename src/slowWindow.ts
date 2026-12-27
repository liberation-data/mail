/*
 * Tells the app when the window was slow to answer (#665), for its log (electron/slow-window.cjs): a click or a key
 * after which nothing was drawn for half a second, and a stretch as long in which the page was busy, so that nothing
 * answered: a swipe on a trackpad too, whose steps the browser doesn't time. Only what it was and milliseconds.
 */

/** As electron/slow-window.cjs SLOW. */
const SLOW = 500

type Tell = (what: 'click' | 'key' | 'busy', waited: number, worked: number, drawn: number) => void
/** The browser's timing of an event (PerformanceEventTiming): [interactionId] is 0 for one that is no click, tap or key. */
type Timed = Pick<PerformanceEntry, 'name' | 'startTime' | 'duration'> & { processingStart: number; processingEnd: number; interactionId?: number }

/**
 * Each slow click or key once, though it comes as several events (pointerdown, then pointerup and click): from the
 * slowest of them on, how long the first waited for the page, the page worked on them, and what they changed took to be drawn.
 * Only what came before that drawing: a button may be held down for long, and the browser tells of its pointerdown at the pointerup.
 */
function slowOnes(entries: readonly Timed[]): Parameters<Tell>[] {
  const by = new Map<number, Timed[]>()
  for (const e of entries) if (e.interactionId && e.duration >= SLOW) by.set(e.interactionId, [...(by.get(e.interactionId) ?? []), e])
  return [...by.values()].map(events => {
    const slowest = events.reduce((a, b) => (b.duration > a.duration ? b : a))
    const drawn = slowest.startTime + slowest.duration
    const same = events.filter(e => e === slowest || (e.startTime >= slowest.startTime && e.processingStart <= drawn))
    const begun = Math.min(drawn, ...same.map(e => e.processingStart))
    const done = Math.min(drawn, Math.max(...same.map(e => e.processingEnd)))
    // 'input' is typing through an input method (ibus, an accent's dead key).
    return [/^(key|input)/.test(slowest.name) ? 'key' : 'click', Math.max(0, begun - slowest.startTime), done - begun, drawn - done]
  })
}

/** Starts telling. Gives what stops it. */
export function watchSlowWindow(tell: Tell | undefined, Observer: typeof PerformanceObserver | undefined = globalThis.PerformanceObserver): () => void {
  if (!tell || !Observer) return () => {}
  // A window that isn't seen draws nothing till it is.
  const seen = () => document.visibilityState === 'visible'
  const watch = (type: string, heard: (entries: PerformanceEntryList) => void) => {
    const observer = new Observer(list => seen() && heard(list.getEntries()))
    // Unknown to this browser: not told.
    try {
      observer.observe({ type, durationThreshold: SLOW } as PerformanceObserverInit)
    } catch {
      return () => {}
    }
    return () => observer.disconnect()
  }
  const stops = [
    watch('event', entries => {
      for (const one of slowOnes(entries as unknown as Timed[])) tell(...one)
    }),
    watch('longtask', entries => {
      for (const e of entries) if (e.duration >= SLOW) tell('busy', 0, e.duration, 0)
    }),
  ]
  return () => stops.forEach(stop => stop())
}
