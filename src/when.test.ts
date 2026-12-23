import { describe, expect, it } from 'vitest'
import { when } from './ui'

describe('a row\'s date', () => {
  const at = new Date(2026, 11, 19, 15, 0)
  it('says the year for mail from another year, and not for this year\'s', () => {
    expect(when(new Date(2023, 4, 28, 10, 0).toISOString(), at)).toBe('28 May 2023')
    expect(when(new Date(2025, 11, 3, 10, 0).toISOString(), at)).toBe('3 Dec 2025')
    expect(when(new Date(2026, 4, 28, 10, 0).toISOString(), at)).toBe('28 May')
  })
  it('a time today, Yesterday, then the weekday this week', () => {
    expect(when(new Date(2026, 11, 19, 9, 5).toISOString(), at)).toMatch(/^9:05\s?am$/i)
    expect(when(new Date(2026, 11, 18, 9, 5).toISOString(), at)).toBe('Yesterday')
    expect(when(new Date(2026, 11, 15, 9, 5).toISOString(), at)).toBe('Tuesday')
  })
  it('moves on with the clock: today\'s mail is Yesterday after midnight', () => {
    const msg = new Date(2026, 11, 19, 9, 5).toISOString()
    expect(when(msg, new Date(2026, 11, 20, 0, 30))).toBe('Yesterday')
  })
  it('Yesterday too when that day had only 23 hours, as the clocks went forward', () => {
    const tz = process.env.TZ
    process.env.TZ = 'Australia/Sydney'
    try {
      expect(when(new Date(2026, 9, 4, 9, 5).toISOString(), new Date(2026, 9, 5, 8, 0))).toBe('Yesterday')
    } finally {
      if (tz === undefined) delete process.env.TZ
      else process.env.TZ = tz
    }
  })
})
