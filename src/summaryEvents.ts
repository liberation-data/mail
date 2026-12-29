/*
 * Which summaries of conversations changed, from the service's `summaries` events (source.ts), for the reader showing
 * one (conversationSummary.tsx). Apart from both, as neither needs the other.
 */
const listeners = new Set<(ids: readonly string[] | null) => void>()

/** Tells [told] the ids of summaries written, or that couldn't be; null: any may have changed. Gives what stops it. */
export function onSummaries(told: (ids: readonly string[] | null) => void): () => void {
  listeners.add(told)
  return () => void listeners.delete(told)
}

export function summariesChanged(ids: readonly string[] | null): void {
  for (const l of [...listeners]) l(ids)
}
