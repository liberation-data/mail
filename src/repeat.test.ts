import { describe, expect, it } from 'vitest'
import table from '../service/src/test/resources/repeat-cases.json'
import { dayFrom, everyFrom, MAX_TIMES, repeatChoices, repeatWords, untilFrom } from './repeat'
import type { Repeat } from './repeat'

/* How a meeting repeats (#242), by the table the service's own test reads (RepeatTest.kt). */
describe('how a meeting repeats', () => {
  it.each(table.cases.map(c => [c.words, c] as const))('%s', (words, c) => {
    const first = dayFrom(c.first)!
    const repeat = c.repeat as Repeat
    expect(repeatWords(repeat, first)).toBe(words)
    const sent = ('sent' in c ? c.sent : c.repeat) as Repeat
    expect(everyFrom(repeat.every, first)).toBe(sent.every)
    // Offered under the words it is then sent with.
    expect(words.startsWith(repeatChoices(first).find(o => o.value === sent.every)!.label)).toBe(true)
  })

  it('goes as many times as the service takes', () => expect(MAX_TIMES).toBe(table.maxTimes))

  it('offers the weekday of the month, the last one, or both, as the day is', () => {
    const offered = (day: string) => repeatChoices(dayFrom(day)).map(o => o.label).filter(l => /first|second|third|fourth|last/.test(l))
    expect(offered('2026-12-22')).toEqual(['Every month on the fourth Tuesday'])
    expect(offered('2026-12-28')).toEqual(['Every month on the fourth Monday', 'Every month on the last Monday'])
    expect(offered('2026-12-29')).toEqual(['Every month on the last Tuesday'])
    expect(repeatChoices(null)).toHaveLength(6)
  })

  it('no such day is none, and the last day offered is three months on', () => {
    expect(['', '2026-02-30', '2026-13-01', '22/12/2026'].map(dayFrom)).toEqual([null, null, null, null])
    expect(untilFrom(dayFrom('2026-12-22')!)).toBe('2027-03-22')
  })
})
