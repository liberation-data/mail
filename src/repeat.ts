/*
 * How a meeting repeats (#242): New invitation's Repeat choices and their words, and the banner's on its copy in Sent.
 * The service sends it (invites/Repeat.kt); both are kept to the same words and rules by the table their tests read,
 * service/src/test/resources/repeat-cases.json.
 */

/** Each week on the first day's weekday; each month on its date, its weekday of the month (the fourth Tuesday), or the last such weekday. */
export type RepeatEvery = 'daily' | 'weekly' | 'monthly' | 'monthlyWeekday' | 'monthlyLast' | 'yearly'

/** With neither `until` (its last day, `2027-03-23`) nor `times` (how many in all, the first counted), it goes on. */
export interface Repeat {
  readonly every: RepeatEvery
  readonly until?: string | null
  readonly times?: number | null
}

/** The most times the service takes (Repeat.MAX_TIMES). */
export const MAX_TIMES = 999

const NTH = ['first', 'second', 'third', 'fourth']
/** `2026-12-22` as a date, noon UTC; null for no such day. */
export const dayFrom = (day: string): Date | null => {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(day)) return null
  const d = new Date(`${day}T12:00:00Z`)
  return !Number.isNaN(d.getTime()) && d.toISOString().startsWith(day) ? d : null
}
// en-US for its short names, the service's own (Jun, Sep); put in the reader's order here.
const part = (d: Date, options: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat('en-US', { ...options, timeZone: 'UTC' }).format(d)
const ordinal = (n: number) => `${n}${n >= 11 && n <= 13 ? 'th' : (['th', 'st', 'nd', 'rd'][n % 10] ?? 'th')}`
const nth = (d: Date) => Math.floor((d.getUTCDate() - 1) / 7) + 1
const lastOfMonth = (d: Date) => new Date(d.getTime() + 7 * 86_400_000).getUTCMonth() !== d.getUTCMonth()

/** [every] as it is from [first]: a month's fifth Tuesday is its last, and only one in its last seven days is. */
export function everyFrom(every: RepeatEvery, first: Date): RepeatEvery {
  if (every === 'monthlyWeekday' && nth(first) > 4) return 'monthlyLast'
  if (every === 'monthlyLast' && !lastOfMonth(first)) return 'monthlyWeekday'
  return every
}

/** "Every week on Tuesday". */
export function ruleWords(every: RepeatEvery, first: Date): string {
  const weekday = part(first, { weekday: 'long' })
  const d = first.getUTCDate()
  switch (everyFrom(every, first)) {
    case 'daily':
      return 'Every day'
    case 'weekly':
      return `Every week on ${weekday}`
    case 'monthly':
      return `Every month on the ${ordinal(d)}${d > 28 ? ', in months that have one' : ''}`
    case 'monthlyWeekday':
      return `Every month on the ${NTH[nth(first) - 1]} ${weekday}`
    case 'monthlyLast':
      return `Every month on the last ${weekday}`
    case 'yearly':
      return `Every year on ${d} ${part(first, { month: 'long' })}${d === 29 && first.getUTCMonth() === 1 ? ', in leap years' : ''}`
  }
}

/** "Tue 23 Mar 2027". */
export const dayWords = (d: Date): string => `${part(d, { weekday: 'short' })} ${d.getUTCDate()} ${part(d, { month: 'short' })} ${d.getUTCFullYear()}`

/** "Every week on Tuesday, until Tue 23 Mar 2027", for a meeting whose first day is [first]. */
export function repeatWords(r: Repeat, first: Date): string {
  const until = r.until ? dayFrom(r.until) : null
  return `${ruleWords(r.every, first)}${until ? `, until ${dayWords(until)}` : r.times ? `, ${r.times} times` : ''}`
}

/** What Repeat offers for a meeting on [first] (none chosen yet: null, each in its general words), in order; the last weekday only where it is one. */
export function repeatChoices(first: Date | null): readonly { readonly value: RepeatEvery; readonly label: string }[] {
  if (!first) {
    return [
      { value: 'daily', label: 'Every day' },
      { value: 'weekly', label: 'Every week' },
      { value: 'monthly', label: 'Every month on the same date' },
      { value: 'monthlyWeekday', label: 'Every month on the same weekday' },
      { value: 'monthlyLast', label: 'Every month on the last such weekday' },
      { value: 'yearly', label: 'Every year' },
    ]
  }
  const all: readonly RepeatEvery[] = ['daily', 'weekly', 'monthly', 'monthlyWeekday', 'monthlyLast', 'yearly']
  return all.filter(e => everyFrom(e, first) === e).map(value => ({ value, label: ruleWords(value, first) }))
}

/** Three months after [first]: the last day offered to begin with. */
export function untilFrom(first: Date): string {
  const d = new Date(first)
  d.setUTCMonth(d.getUTCMonth() + 3)
  return d.toISOString().slice(0, 10)
}
