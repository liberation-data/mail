import { chips, reading, understand } from './search'
import type { Filters, Part } from './search'
import type { SavedPerson } from './savedPeople'

/*
 * Changing what a search asks for one part at a time (#766): the words stay the only rule, so a part taken away or changed
 * is a change of the words it came from, which `reading` says. What is given has been read again, and says what was asked
 * for and nothing else; null where the words can't say it, and the person edits them.
 */

export const PARTS: readonly Part[] = ['from', 'has', 'unread', 'flagged', 'since', 'topic']

/** Whether [f] asks for [part]. */
export const asksFor = (f: Filters, part: Part): boolean => (part === 'topic' ? f.topic.length > 0 : Boolean(f[part]))

/** What a chip says of [part] alone. */
export const partLabel = (f: Filters, part: Part): string => chips({ topic: [], [part]: f[part] })[0] ?? ''

/** What [part] is, to tell two readings apart: a month's names aside, which go with whether there are other words. */
const saidOf = (f: Filters, part: Part): string =>
  part === 'since' ? JSON.stringify(f.since && [f.since.label, f.since.at, f.since.until]) : JSON.stringify((part === 'topic' ? f.topic : f[part]) ?? null)

/** Words that led to a part, and say nothing without it: "the last week" in "mail that came in the last week". */
const LEADS = new Set('from by in on of for since after before during the a an my at to about with and that i we what who did has'.split(' '))

/** One part to change: [is], what it is to be read as (none: gone); [phrases], ways to say it, best first. */
export interface PartChange {
  readonly part: Part
  readonly phrases?: readonly string[]
  readonly is?: (f: Filters) => boolean
}

/** [query] with one part gone, changed or added, else null; as it is where it says that already. A change goes where the part was; one added goes to the start or the end, where it is read. */
export function rewritten(query: string, { part, phrases, is }: PartChange, saved: readonly SavedPerson[] = []): string | null {
  const words = query.split(/\s+/).filter(Boolean)
  const { filters: before, said } = reading(query, saved)
  const asked = (f: Filters) => is?.(f) ?? false
  if (phrases?.map(p => understand(p, saved)).some(f => asked(f) && saidOf(f, part) === saidOf(before, part))) return query
  const wanted = (f: Filters) => (phrases ? asked(f) && saidOf(f, part) !== saidOf(before, part) : !asksFor(f, part))
  /** The first of [ways] that says the part as asked, and all the rest as it was. */
  const right = (ways: readonly (readonly string[])[]): string | null =>
    ways.map(tidy).find(text => {
      const f = understand(text, saved)
      return wanted(f) && PARTS.every(p => p === part || saidOf(f, p) === saidOf(before, p))
    }) ?? null

  if (!said[part].size) {
    const [start, end] = [(p: string) => [p, ...words], (p: string) => [...words, p]]
    const ends = part === 'since' || part === 'from' ? [end, start] : [start, end]
    return right((phrases ?? []).flatMap(p => ends.map(put => put(p))))
  }

  const own = [...said[part]].sort((a, b) => a - b)
  const led = leads(words, own)
  if (phrases) {
    // Another kind of file is followed as this one was: "PDFs of dogs".
    if (part === 'has' && /^(of|with)$/i.test(words[own.at(-1)!]!)) own.pop()
    const at = own[0]!
    return right(
      // It says what leads to it itself ("in October", "from Tess"); but "with PDFs" as "with photos".
      [...(part === 'has' ? [] : [led]), new Set<number>()].flatMap(gone => {
        const put = (p: string) => words.flatMap((w, i) => (i === at ? [p] : own.includes(i) || gone.has(i) ? [] : [w]))
        const rest = words.filter((_, i) => !own.includes(i) && !gone.has(i))
        return [...phrases.map(put), ...phrases.map(p => [...rest, p]), ...phrases.map(p => [p, ...rest])]
      }),
    )
  }
  // With what led to it; else alone; else with the words that only say it is mail that came, which say so only beside a date or a sender.
  const without = (gone: ReadonlySet<number>) => words.filter((_, i) => !gone.has(i))
  const came = new Set([...own, ...said.came])
  return right([new Set([...own, ...led]), new Set(own), new Set([...came, ...leads(words, [...came])])].map(without))
}

/** The places in [words] of those that led to the ones at [own]. */
function leads(words: readonly string[], own: readonly number[]): ReadonlySet<number> {
  const led = new Set<number>()
  for (const at of own) for (let i = at - 1; LEADS.has(words[i]?.toLowerCase() ?? ''); i--) led.add(i)
  return led
}

/** [words] as a person would leave them: no "and" to begin with, nor a comma at the end. */
const tidy = (words: readonly string[]): string => words.join(' ').replace(/^and /i, '').replace(/[,;]+$/, '')
