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
