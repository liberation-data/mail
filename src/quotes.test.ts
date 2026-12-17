import { describe, expect, it } from 'vitest'
import { parsePlain } from '@liberation-data/desk/editor'
import { historyStart } from './quotes'

describe('where a plain-text reply quotes its history', () => {
  it('starts at the "wrote:" line above the quote', () => {
    const b = parsePlain('Thanks, done.\n\nOn 16 Dec, Alex wrote:\n> Could you send it?')
    expect(historyStart(b)).toBe(1)
  })
  it('starts at the quote when nothing introduces it', () => {
    const b = parsePlain('Thanks, done.\n\n> Could you send it?')
    expect(historyStart(b)).toBe(1)
    expect(b[1]!.kind).toBe('quote')
  })
  it('is -1 when nothing is quoted, and 0 for a message that is all quote', () => {
    expect(historyStart(parsePlain('Just a note.'))).toBe(-1)
    expect(historyStart(parsePlain('> only quoted'))).toBe(0)
  })
})
