import { currentTime, knownPeople, person } from './data'
import type { Attachment, Thread } from './data'
import { newestFirst } from './store'

/*
 * Plain-English search, simulated. In the real app Qwen3 4B, held to a JSON schema, turns the words into
 * the same Filters, and Qwen3-Embedding matches the topic by meaning. Here a few rules and a small table of
 * related words stand in for both, so the prototype shows the feel: understood filters as chips, results
 * as you type, and pictures found by what is in them.
 */

/** What a search asks for, as understood: every field narrows; `topic` is matched by meaning. Shown as chips. */
export interface Filters {
  readonly from?: { readonly label: string; readonly ids: readonly string[] }
  readonly has?: 'photo' | 'pdf' | 'attachment'
  readonly unread?: boolean
  readonly flagged?: boolean
  /** From `at`, and before `until` when the words named a span ("in June": the month). */
  readonly since?: { readonly label: string; readonly at: Date; readonly until?: Date }
  /** Words matched by meaning against subjects, bodies and picture captions. */
  readonly topic: readonly string[]
}

/** One matching thread, with why: its score, the pictures that matched, and the passage to show. */
export interface Hit {
  readonly thread: Thread
  readonly score: number
  /** Pictures or files in it that matched, shown in the result. */
  readonly matched: readonly Attachment[]
  /** The sentence that best answers the words, and who wrote it: what a result shows, not the first line. */
  readonly passage: { readonly text: string; readonly from: string; readonly at: string } | null
}

/** Stand-in for embeddings: words and what they are near. */
const NEAR: Record<string, readonly string[]> = {
  nature: ['nature', 'outdoors', 'forest', 'trees', 'waterfall', 'beach', 'ocean', 'mountains', 'park', 'grass', 'trail', 'sunrise', 'ferns', 'creek'],
  outdoors: ['outdoors', 'nature', 'trail', 'park', 'beach', 'mountains'],
  house: ['house', 'rental', 'application', 'property', 'floor plan', 'kitchen', 'viewing', 'street'],
  rental: ['rental', 'house', 'application', 'occupant', 'property'],
  bike: ['bike', 'ride', 'trail', 'chain', 'cassette', 'brake', 'cycles', 'mountain'],
  ride: ['ride', 'bike', 'trail', 'loop', 'summit', 'dawn'],
  money: ['invoice', 'receipt', 'payment', 'bas', 'total', '$'],
  invoice: ['invoice', 'receipt', 'bas', 'payment'],
  receipt: ['receipt', 'invoice', 'total'],
  tax: ['bas', 'invoices', 'receipt', 'lodge', 'quarter'],
  trip: ['trip', 'flight', 'check-in', 'melbourne', 'beach house', 'weekend'],
  holiday: ['beach', 'weekend', 'trip', 'beach house'],
  work: ['runtime', 'retries', 'launch', 'pr', 'milestones', 'invoice', 'tool'],
  dogs: ['dogs', 'park'],
  food: ['dinner', 'fruit', 'coffee', 'kitchen', 'grocer'],
}

const STOP = new Set(
  ('a an the of to in on at for with and or me my i about from that this those these any some all show find mail mails email emails message messages ' +
    'thread threads which where who what when how why has have had are is was were we us our you your do does did going get got there it ' +
    'can could should would will said say says tell')
    .split(' '),
)

/** A question, not a search: answer it at the top of the results. */
export const isQuestion = (query: string) => /\?\s*$/.test(query) || /^\s*(who|what|when|where|how|why|did|does|do|is|are|was|were|which|can)\b/i.test(query)

const MONTHS = ['january', 'february', 'march', 'april', 'may', 'june', 'july', 'august', 'september', 'october', 'november', 'december']

/** Plain words → filters. Whatever no rule takes is left as topic words. Stands in for Qwen3 4B (the address rule stays). */
export function understand(query: string): Filters {
  let from: Filters['from']
  // "from:ada@example.org" (as Show mail from this sender writes it) or "from ada@example.org": that address
  // exactly, taken before the full stops in it are read as punctuation.
  const address = / from:? *([^\s@]+@[^\s@]+\.[^\s@]+?)[?.,!]?(?= )/.exec(` ${query.toLowerCase()} `)
  if (address) {
    const email = address[1]!
    query = ` ${query.toLowerCase()} `.replace(address[0], ' ')
    const ids = knownPeople().filter(p => p.email.toLowerCase() === email).map(p => p.id)
    // Real mail's people are their addresses, so one not met yet is still that address.
    from = { label: email, ids: ids.length ? ids : [email] }
  }
  let q = ` ${query.toLowerCase().replace(/[?.,!]/g, ' ')} `
  const take = (re: RegExp): RegExpMatchArray | null => {
    const m = q.match(re)
    if (m) q = q.replace(m[0], ' ')
    return m
  }
  // "from a friend", "from my brother": the sender is the word after the article, not "a" (in every name).
  const f = from ? null : q.match(/ from (?:(?:the|a|an|my) )?([a-z&'.-]+(?: [a-z&'.-]+)?)/)
  if (f) {
    const words = f[1]!.split(' ')
    // Try the two words, then the first alone ("from marco about…").
    for (const w of [words.join(' '), words[0]!]) {
      const ids = knownPeople().filter(p => [p.name, p.org ?? '', p.role ?? '', p.email].some(s => s.toLowerCase().includes(w))).map(p => p.id)
      if (ids.length) {
        // Only the sender's words go; a second word stays where it was, so "from tess this week" still reads "this week".
        q = q.replace(f[0], ` ${w === words.join(' ') ? '' : words.slice(1).join(' ')}`)
        const only = ids.length === 1 ? person(ids[0]!) : undefined
        from = { label: only ? only.name : titleCase(w), ids }
        break
      }
    }
  }
  let has: Filters['has']
  if (take(/ (photos?|pictures?|pics|images?)( of| with)? /)) has = 'photo'
  else if (take(/ (pdfs?|documents?) /)) has = 'pdf'
  else if (take(/ (attachments?|files?) /)) has = 'attachment'
  const unread = Boolean(take(/ (unread|new|haven'?t read) /))
  const flagged = Boolean(take(/ (flagged|important|starred) /))
  let since: Filters['since']
  const day = 86_400_000
  const NOW = currentTime()
  if (take(/ today /)) since = { label: 'Today', at: new Date(NOW.getTime() - 10 * 3_600_000) }
  else if (take(/ yesterday /)) since = { label: 'Since yesterday', at: new Date(NOW.getTime() - 34 * 3_600_000) }
  else if (take(/ (this|last|past) week /)) since = { label: 'Last 7 days', at: new Date(NOW.getTime() - 7 * day) }
  else if (take(/ (this|last|past) month /)) since = { label: 'Last 30 days', at: new Date(NOW.getTime() - 30 * day) }
  else {
    // "since June" is from June on; "in June", "for June", "from June", "during June" or "June" alone is the month.
    // A bare "may" is mostly the verb: that month needs its "in" (or for, since…).
    const m =
      take(new RegExp(` (since|after|in|for|from|during|of) (${MONTHS.join('|')}) `)) ??
      take(new RegExp(` ()(${MONTHS.filter(n => n !== 'may').join('|')}) `))
    if (m) {
      const month = MONTHS.indexOf(m[2]!)
      const year = month > NOW.getUTCMonth() ? NOW.getUTCFullYear() - 1 : NOW.getUTCFullYear()
      const at = new Date(Date.UTC(year, month, 1))
      since = m[1] === 'since' || m[1] === 'after'
        ? { label: `Since ${titleCase(m[2]!)}`, at }
        : { label: titleCase(m[2]!), at, until: new Date(Date.UTC(year, month + 1, 1)) }
    }
  }
  const topic = q.split(/\s+/).filter(w => w && !STOP.has(w))
  return {
    ...(from ? { from } : {}),
    ...(has ? { has } : {}),
    ...(unread ? { unread } : {}),
    ...(flagged ? { flagged } : {}),
    ...(since ? { since } : {}),
    topic,
  }
}

/** Whether a time is in a since filter's span. */
export const inSpan = (t: Date, since: NonNullable<Filters['since']>) => t >= since.at && (!since.until || t < since.until)

const titleCase = (s: string) => s.replace(/\b\w/g, c => c.toUpperCase())

/**
 * A rough singular: bikes → bike, holidays → holiday, retries → retry. Keys into NEAR. Short words keep their
 * ending (bas, ties, coming are not ba, ty, com), and so do -ss words (miss is not mis).
 */
const stem = (w: string) =>
  (w.length > 6 ? w.replace(/ing$/, '') : w).replace(/(?<=..)ies$/, 'y').replace(/(?<=[xz]|[cs]h)es$/, '').replace(/(?<=..[^s])s$/, '')

/** The forms of a word to find inside text: its singular, and for a -y word its -ies plural too (retry, retries). */
const forms = (w: string): string[] => {
  const s = stem(w)
  return /[^aeiou]y$/.test(s) ? [s, `${s.slice(0, -1)}ies`] : [s]
}

/** The words near this one, looked up by its singular so a plural finds them too. */
const near = (w: string): readonly string[] =>
  // `stem` turns -ies into -y, so "movies" is "movy": the plain -s form ("movie") is tried too.
  NEAR[stem(w)] ?? NEAR[w.replace(/s$/, '')] ?? NEAR[w] ?? []

/** What in a text answers one word: the word itself (`own`), else the near words found; nothing if neither. */
const answers = (t: string, w: string): { readonly parts: readonly string[]; readonly own: boolean } => {
  const own = forms(w).filter(f => t.includes(f))
  return own.length ? { parts: own, own: true } : { parts: near(w).filter(n => t.includes(n)), own: false }
}

/** Text as a regex, matched literally: topic words are typed by the user and NEAR holds "$". */
export const literal = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')

/** How well a piece of text answers the topic: 2 for the word itself, 1 for a near word; 0 if any word is missing. */
function closeness(text: string, topic: readonly string[]): number {
  const t = text.toLowerCase()
  let score = 0
  for (const w of topic) {
    const a = answers(t, w)
    if (!a.parts.length) return 0
    score += a.own ? 2 : 1
  }
  return score
}

/** What a picture or file is searched by: the vision model's caption and tags. */
const described = (a: Attachment) => `${a.caption ?? ''} ${a.tags.join(' ')}`

/**
 * The threads that match, best first. `keep` names threads that stay in an unread search though they have
 * since been read (the one being shown), so showing a result doesn't make it vanish.
 */
export function search(threads: readonly Thread[], filters: Filters, keep?: ReadonlySet<string>): Hit[] {
  const hits: Hit[] = []
  for (const thread of threads) {
    if (thread.mailbox === 'trash') continue
    if (filters.unread && !thread.unread && !keep?.has(thread.id)) continue
    if (filters.flagged && !thread.flagged) continue
    const messages = thread.messages.filter(
      m => (!filters.from || filters.from.ids.includes(m.from)) && (!filters.since || inSpan(new Date(m.at), filters.since)),
    )
    if (!messages.length) continue
    const files = messages.flatMap(m => m.attachments ?? []).filter(a => !filters.has || filters.has === 'attachment' || a.kind === filters.has)
    if (filters.has && !files.length) continue
    let score = 1
    let matched: Attachment[] = []
    if (filters.topic.length) {
      if (filters.has) {
        // Asked for pictures or files: the topic is about what is in them.
        matched = files.filter(a => closeness(described(a), filters.topic) > 0)
        score = Math.max(0, ...matched.map(a => closeness(described(a), filters.topic)))
      } else {
        const text = `${thread.subject} ${messages.map(m => m.body).join(' ')} ${files.map(described).join(' ')}`
        score = closeness(text, filters.topic)
        matched = files.filter(a => closeness(described(a), filters.topic) > 0)
      }
      if (score === 0) continue
    } else if (filters.has) {
      matched = files
    }
    hits.push({ thread, score, matched, passage: bestPassage(messages, filters.topic) })
  }
  return hits.sort((a, b) => b.score - a.score || newestFirst(a.thread, b.thread))
}

/** The filters as words, for the chips under the search field. */
export function chips(f: Filters): string[] {
  return [
    ...(f.from ? [`From: ${f.from.label}`] : []),
    ...(f.has ? [f.has === 'photo' ? 'Has photos' : f.has === 'pdf' ? 'Has PDFs' : 'Has attachments'] : []),
    ...(f.unread ? ['Unread'] : []),
    ...(f.flagged ? ['Flagged'] : []),
    ...(f.since ? [f.since.label] : []),
    ...(f.topic.length ? [`About: ${f.topic.join(' ')}`] : []),
  ]
}

/** The words to mark in a passage: each topic word, or the near word that stood in for it. */
export function marks(text: string, topic: readonly string[]): string[] {
  const t = text.toLowerCase()
  const out: string[] = []
  // Mark whole words, not just the part that matched: "rainforest", not "rain[forest]".
  const whole = (part: string) => t.match(new RegExp(`\\w*${literal(part)}\\w*`, 'g')) ?? []
  for (const w of topic) for (const part of answers(t, w).parts) out.push(...whole(part))
  return out
}

function bestPassage(messages: readonly Thread['messages'][number][], topic: readonly string[]): Hit['passage'] {
  let best: Hit['passage'] = null
  let bestScore = 0
  for (const m of messages) {
    const sentences = m.body
      .replace(/\n+/g, ' ')
      .split(/(?<=[.!?])\s+/)
      .filter(x => x.length > 12 && !/^(hi|hey|morning|thanks|kind regards|warm regards|cheers)\b/i.test(x))
    for (const text of sentences) {
      // Any one topic word counts here: a passage need not hold them all.
      const score = topic.reduce((n, w) => n + closeness(text, [w]), 0)
      if (score > bestScore) {
        bestScore = score
        best = { text, from: m.from, at: m.at }
      }
    }
  }
  if (best) return best
  const last = messages.at(-1)
  return last ? { text: last.body.replace(/\n+/g, ' ').replace(/^(Hi|Hey|Morning)[^,]*,\s*/i, '').slice(0, 160), from: last.from, at: last.at } : null
}

/** Answers Qwen3 4B would give from the best thread; stand-ins keyed by thread. */
export const ANSWERS: Record<string, string> = {
  't-ride': 'At the summit car park, 5:45 am on Saturday, rolling out at 6:00. Sam offered you a lift at 5:15.',
  't-banksia': 'The viewing at 14 Banksia Street is Saturday at 10:15. Tess still needs an approved-occupant form for each adult.',
  't-tax': 'Ada needs your December invoices and the new laptop receipt by Friday.',
  't-service': 'Ferri Cycles charged $312.50: new chain and cassette, rear brake bled, back wheel trued.',
  't-agent': 'Retries go in the runtime with backoff, capped per run at 3 tries and 60 s. Noah is waiting on your yes to open the PR.',
  't-beach': 'Sam offered the beach house for the long weekend in January; you asked for the Saturday and Sunday nights.',
  't-trip': 'Flight SA 412, Sydney to Melbourne, Thursday 17 December at 7:05 am. Check-in is open.',
  't-falls': 'Lena walked to the falls and sent two photos; she suggests going back in autumn.',
}
