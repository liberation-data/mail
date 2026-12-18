import { describe, expect, it } from 'vitest'
import { inReadingOrder } from './readingPrefs'

describe('the order a conversation is read in', () => {
  it('newest first puts the latest message at the top', () => expect(inReadingOrder([1, 2, 3], true)).toEqual([3, 2, 1]))
  it('oldest first keeps the order it was written in', () => expect(inReadingOrder([1, 2, 3], false)).toEqual([1, 2, 3]))
  it('leaves the thread itself as it was', () => {
    const m = [1, 2, 3]
    inReadingOrder(m, true)
    expect(m).toEqual([1, 2, 3])
  })
})
