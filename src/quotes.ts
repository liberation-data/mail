/** What the reader needs of a message to choose what opens: who sent it. */
interface Sent {
  readonly id: string
  readonly from: string
}

/**
 * The messages a thread opens with, oldest first. Read: the newest. Unread: what arrived since your own last reply
 * (all of it, so a long thread doesn't open on your own message with the new one out of sight below), or the newest
 * two when you haven't written. The reader scrolls to the first of these.
 */
export function opensWith(messages: readonly Sent[], unread: boolean, me: string): string[] {
  const last = messages.at(-1)
  if (!last) return []
  if (!unread) return [last.id]
  const mine = messages.findLastIndex(m => m.from === me)
  const fresh = mine >= 0 ? messages.slice(mine + 1) : messages.slice(-2)
  return (fresh.length ? fresh : [last]).map(m => m.id)
}
