import { chips, understand } from './search'
import type { Filters } from './search'
import type { SavedPerson } from './savedPeople'

/*
 * Changing what a search asks for one part at a time (#766): the words stay the only rule, so a part taken away or changed
 * is a change of the words it came from. Which those are, `understand` doesn't say: runs of the words are tried without
 * them, and the ones that read as everything but that part are it. What is given has been read again, and says what was
 * asked for and nothing else; null where no such words are found, and the person edits them.
 */

export type Part = 'from' | 'has' | 'unread' | 'flagged' | 'since' | 'topic'

export const PARTS: readonly Part[] = ['from', 'has', 'unread', 'flagged', 'since', 'topic']

/** Whether [f] asks for [part]. */
export const asksFor = (f: Filters, part: Part): boolean => (part === 'topic' ? f.topic.length > 0 : Boolean(f[part]))

/** What a chip says of [part] alone. */
export const partLabel = (f: Filters, part: Part): string => chips({ topic: [], [part]: f[part] })[0] ?? ''

/** What [part] is, to tell two readings apart: a month's names aside, which go with whether there are other words. */
const said = (f: Filters, part: Part): string =>
  part === 'since' ? JSON.stringify(f.since && [f.since.label, f.since.at, f.since.until]) : JSON.stringify((part === 'topic' ? f.topic : f[part]) ?? null)

/** The most words one part is said in: "what did Ada Lindqvist send", "since Sunday the 5th of June 2025". */
const LONGEST_RUN = 8
/** Words that say nothing without the part after them, and without the one before. */
const LEADS = new Set('from by in on of for since after before during the a an my this last past what did has with and that i we'.split(' '))
const TRAILS = new Set(['of', 'with'])
/** Words that join what the mail is about to the rest. */
const JOINS = new Set([...LEADS, 'about', 'at', 'to'])

/** [words] as the topic has them. */
const topicWords = (words: readonly string[]) => words.join(' ').toLowerCase().replace(/[?.,!]/g, ' ').split(/\s+/)
/** Whether [rest], left once [run] is out, has too few of a word of [topic]: seen without a reading, which is slow with a big address book. */
const losesTopic = (topic: readonly string[], run: readonly string[], rest: readonly string[]): boolean => {
  const left = topicWords(rest)
  const count = (words: readonly string[], w: string) => words.filter(x => x === w).length
  return topicWords(run).some(w => count(topic, w) > count(left, w))
}

/** One part to change: [is], what it is to be read as (none: gone); [phrases], ways to say it, best first. */
export interface PartChange {
  readonly part: Part
  readonly phrases?: readonly string[]
  readonly is?: (f: Filters) => boolean
}

/**
 * [query] with one part gone, changed or added, else null. A change goes where the part was; one added goes to the
 * start or the end, where it is read. The shortest run that will do is taken out, with the words that led to it, so
 * "from" doesn't stay without its year and "about" stays with what follows it.
 */
export function rewritten(query: string, { part, phrases, is }: PartChange, saved: readonly SavedPerson[] = []): string | null {
  const words = query.split(/\s+/).filter(Boolean)
  const before = understand(query, saved)
  const others = PARTS.filter(p => p !== part).map(p => said(before, p)).join()
  /** Whether [text] says all the rest as it was, and the part as asked. */
  const right = (text: string, wanted: (f: Filters) => boolean) => {
    const f = understand(text, saved)
    return wanted(f) && PARTS.filter(p => p !== part).map(p => said(f, p)).join() === others
  }
  const gone = (f: Filters) => !asksFor(f, part)
  if (!asksFor(before, part)) {
    const ends = part === 'since' || part === 'from' ? (p: string) => [[...words, p], [p, ...words]] : (p: string) => [[p, ...words], [...words, p]]
    return (phrases ?? []).flatMap(ends).map(w => w.join(' ')).find(text => right(text, is ?? gone)) ?? null
  }
  if (part === 'topic') return withoutTopic(words, before, saved)
  const other = (f: Filters) => (is ?? gone)(f) && said(f, part) !== said(before, part)
  /** The words with a phrase in place of [length] of them from [at], if that is read as asked. */
  const put = (at: number, length: number) => {
    const [start, end] = [words.slice(0, at), words.slice(at + length)]
    if (losesTopic(before.topic, words.slice(at, at + length), [...start, ...end])) return undefined
    return phrases?.map(p => [...start, p, ...end].join(' ')).find(text => right(text, other))
  }
  /** Each run of the words a phrase may take the place of, the shortest first. */
  const runs = Array.from({ length: phrases ? Math.min(LONGEST_RUN, words.length) : 0 }, (_, i) => words.slice(i).map((_, at) => [at, i + 1] as const)).flat()
  // A date is changed where it is: taken away, "sent" would go too, which says nothing more only beside one.
  if (part === 'since') {
    for (const [at, length] of runs) {
      let way = put(at, length)
      if (!way) continue
      for (let n = 1, led; LEADS.has(words[at - n]?.toLowerCase() ?? '') && (led = put(at - n, length + n)); n++) way = led
      return way
    }
  }
  for (let length = 1; length <= Math.min(LONGEST_RUN, words.length); length++) {
    for (let at = 0; at + length <= words.length; at++) {
      let [start, end] = [words.slice(0, at), words.slice(at + length)]
      const without = (s: readonly string[], e: readonly string[]) => right([...s, ...e].join(' '), gone)
      if (losesTopic(before.topic, words.slice(at, at + length), [...start, ...end]) || !without(start, end)) continue
      // "from me", "from Will": the rest of the name, which says nothing alone.
      if (part === 'from' && /^(from|by)$/i.test(words[at + length - 1]!) && end.length && without(start, end.slice(1))) end = end.slice(1)
      // Another kind of file is led to and followed as this one was: "emails with PDFs", "PDFs of dogs".
      if (part !== 'has' || !phrases) {
        while (LEADS.has(start.at(-1)?.toLowerCase() ?? '') && without(start.slice(0, -1), end)) start = start.slice(0, -1)
        while (((part === 'has' && TRAILS.has(end[0]?.toLowerCase() ?? '')) || (!start.length && end[0]?.toLowerCase() === 'and')) && without(start, end.slice(1))) end = end.slice(1)
      }
      if (!phrases) return [...start, ...end].join(' ').replace(/[,;]+$/, '')
      const ways = phrases.flatMap(p => [[...start, p, ...end], [...start, ...end, p], [p, ...start, ...end]]).map(w => w.join(' '))
      const way = ways.find(text => right(text, is ?? gone))
      if (way) return way
    }
  }
  // What the rest hangs on can't go, but another can be put where it is: "before October" is when it came only with who it is from.
  // For who it is from, "from Sam" if there is one; else the longest run, or "what did Ada send on Sunday" would be "what did from Tess send on Sunday".
  const isFrom = ([at, length]: readonly [number, number]) => /^(from:\S|(from|by) \S)/i.test(words.slice(at, at + length).join(' '))
  const places = part === 'from' ? [...runs.filter(isFrom), ...runs.toSorted((a, b) => b[1] - a[1])] : part === 'since' ? [] : runs
  for (const [at, length] of places) {
    const way = put(at, length)
    if (way) return way
  }
  return null
}

/**
 * [words] without what the mail is about: its words may be anywhere among the others, so each is taken out where it is,
 * with those that joined it to the rest ("of", "at the"). No other word goes: a surname may say nothing more today.
 */
function withoutTopic(words: readonly string[], before: Filters, saved: readonly SavedPerson[]): string | null {
  const rest = (f: Filters) => PARTS.filter(p => p !== 'topic').map(p => said(f, p)).join()
  let left = [...words]
  for (let f = before; f.topic.length; f = understand(left.join(' '), saved)) {
    /** Whether [ws] say the rest as it was, and [most] words or fewer of what it is about. */
    const right = (ws: readonly string[], most: number) => {
      const without = understand(ws.join(' '), saved)
      return without.topic.length <= most && rest(without) === rest(before)
    }
    /** Where to take out from, up to the word at [i]: it alone, else with those that led to it ("the party last week": "the last week" is another date); -1 for nowhere. */
    const startFor = (i: number) => {
      let start = i
      while (!right(left.toSpliced(start, i - start + 1), f.topic.length - 1)) if (!JOINS.has(left[--start]?.toLowerCase() ?? '')) return -1
      return start
    }
    let at = -1
    const last = left.findIndex((w, i) => topicWords([w]).some(x => f.topic.includes(x)) && (at = startFor(i)) >= 0)
    if (last < 0) return null
    left = left.toSpliced(at, last - at + 1)
    while (JOINS.has(left[at - 1]?.toLowerCase() ?? '') && right(left.toSpliced(at - 1, 1), f.topic.length - 1)) left = left.toSpliced(--at, 1)
    if (!at && left[0]?.toLowerCase() === 'and' && right(left.slice(1), f.topic.length - 1)) left = left.slice(1)
  }
  return left.join(' ').replace(/[,;]+$/, '')
}
