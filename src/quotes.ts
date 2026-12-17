import type { Block } from '@liberation-data/desk/editor'

/**
 * Where a plain-text reply's quoted history starts: its first quote, or the "wrote:" line just before it (the line
 * most mail programs put above what they quote). The reader draws a faint line there, as it does for HTML mail, so
 * the new message stands apart from what it answers. -1: nothing is quoted.
 */
export function historyStart(blocks: readonly Block[]): number {
  const quote = blocks.findIndex(b => b.kind === 'quote')
  if (quote <= 0) return quote
  const before = blocks[quote - 1]!
  return before.kind === 'para' && /:\s*$/.test(before.text) ? quote - 1 : quote
}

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
