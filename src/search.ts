import { currentTime, knownPeople, ME, ownAddresses } from './data'
import type { Attachment, Message, Thread } from './data'
import { folded, startOf, wordsOf } from './folded'
import { plainPreview } from './plainPreview'
import { holdersOf } from './savedPeople'
import type { SavedPerson } from './savedPeople'
import { latest, newestFirst } from './store'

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
  /** From `at`, and before `until` when the words named a span ("in June": the month) or an end ("before June": `at` is 1970). */
  readonly since?: {
    readonly label: string
    readonly at: Date
    readonly until?: Date
    /** What a month is called, where the words may mean the one a thing is for ("invoice for November"): mail from around then that says one of these is found too, first (#6). */
    readonly names?: readonly string[]
  }
  /** Newest first with words too, not best first: a smart mailbox (#7). */
  readonly newest?: boolean
  /** Conversations in the Trash too, which no search typed asks for: a smart mailbox may (#7). */
  readonly trash?: boolean
  /** Conversations in Junk alone, where that is the mailbox open (#850): no other search finds any. */
  readonly junk?: boolean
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

/** What one does with mail: with who or when it came, these say no more about it ("the pictures Ada sent on Sunday"). */
const CAME = 'sent|send|got|received|came|arrived|emailed|wrote'
const CAME_WORDS = new Set(CAME.split('|'))
/** One of them saying that it did: "to send", "to be sent" and "what have I got on Monday" are still to come, and "did I get tickets on Friday" may be. */
const DID_COME = / (?:(?<! be )(?:sent|received|came|arrived|emailed|wrote)|(?<! have (?:i |we )?)got(?! to )|did (?:\S+ ){1,3}send|(?:what|which) (?:\S+ )?did (?:i|we) get|(?:e?mails?|messages?)(?= (?:on|last|after|before) )) /

const DAYS = ['sunday', 'monday', 'tuesday', 'wednesday', 'thursday', 'friday', 'saturday']
/** "two days ago", as it is mostly written. */
const NUMBERS = ['one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten']
const MONTHS = ['january', 'february', 'march', 'april', 'may', 'june', 'july', 'august', 'september', 'october', 'november', 'december']
/** One mail can have come in: "photos from 1985" and "trains after 1900" are not when it did. */
const YEAR = '(?:199\\d|20\\d\\d)'
const DAY_OF_MONTH = '(?:0?[1-9]|[12]\\d|3[01])(?:st|nd|rd|th)?'
/** A whole date: "5 June", "Sunday the 5th of June", "June the 5th", "June 5 2025". Its groups: day and month, or month and day, then the year. */
const DATE = `(?:(?:${DAYS.join('|')}) )?(?:the )?(?:(${DAY_OF_MONTH}) (?:of )?(${MONTHS.join('|')})|(${MONTHS.join('|')}) (?:the )?(${DAY_OF_MONTH}))(?: (${YEAR}))?`
/** A date and nothing else, but for words that only say it is mail: "5 June", "show me emails of 5 June". */
const DATE_ALONE = new RegExp(`^ *(?:(?:show|find|me|my|all|any|the|e?mails?|messages?|on|of) )*${DATE} *$`)
const DATE_OR_YEAR = `(?:${DATE}|(?:${MONTHS.join('|')}) ${YEAR}|${YEAR})`
const PART_OF_DATE = `(?:${DATE_OR_YEAR}|${DAY_OF_MONTH}|${MONTHS.join('|')})`
const JOINED = '(?:to|till|until|through|thru|and|or|&|-|–)'
/** More than one date ("5 June to 10 June", "5 to 10 June", "2023 or 2024"), or from one on: read as either alone, the rest would be hidden. */
const SEVERAL_DATES = new RegExp(` (?:${DATE_OR_YEAR} ${JOINED} (?:the )?${PART_OF_DATE}|${PART_OF_DATE} ${JOINED} ${DATE_OR_YEAR}|from ${DATE_OR_YEAR} (?:to|till|until|through|thru|onwards?|on(?= $))) `)

/** [s] with no case or accents, and one kind of apostrophe: most names are plain letters already. */
const plain = (s: string) => (/^[\x20-\x7e]*$/.test(s) ? s.toLowerCase() : folded(s.replace(/’/g, "'")).text)

/** Words after "from" that say when, or nothing of who: never the start of a name in an address book ("from last week", LastPass). */
const NOT_NAMES = new Set(['this', 'last', 'past', 'today', 'yesterday', 'the', 'a', 'an', 'my'])

/** Things sent, not who sent them: "photos sent in June" isn't Google Photos. */
const THINGS = new Set('photo photos picture pictures pic pics image images pdf pdfs document documents file files attachment attachments invoice invoices receipt receipts bill bills letter letters contract contracts order orders parcel parcels ticket tickets payment payments statement statements reply replies one ones'.split(' '))
/** Words beside "sent" that name no one alone: "invoice just sent" isn't Just Eat, though "Just Eat sent" is. */
const BESIDE = new Set('just not never already also only now finally recently be been new first he she they'.split(' '))

/** Words that may as well be the rest of the search: "from march", "from zelda in may", "from zelda new photos". */
const isSmall = (word: string) => MONTHS.includes(word) || STOP.has(word) || word === 'new'

/** Whether each of [words] starts a word of [name], both plain; a small word ([isSmall]) only as a whole one: "from march" isn't Marchetti. */
const named = (name: string, words: readonly string[]) =>
  words.every(w => (isSmall(w) ? name.split(/[^\p{L}\p{N}]+/u).includes(w) : startOf(name, w) >= 0))

/**
 * Who "from <typed>" names: everyone [saved], in the person's address books, by what they are called there, and everyone the
 * mail is from whose name, work or address holds it. Whoever is in the address books is all of their addresses, so mail
 * from any of them is found (#499). Null: no one. `byName`: only by whole words of a name, as nothing but a verb
 * says that it is one ("the pictures Ada sent"; "to be sent" isn't Ben).
 */
function sendersNamed(typed: string, saved: readonly SavedPerson[], byName = false): Filters['from'] | null {
  const w = plain(typed)
  const words = wordsOf(w)
  // Will is a name beside such a verb.
  if (byName && (words.some(x => STOP.has(x) && x !== 'will') || words.every(x => THINGS.has(x) || BESIDE.has(x) || DAYS.includes(x)))) return null
  const parts = (s: string) => s.split(/[^\p{L}\p{N}]+/u).filter(Boolean)
  // A name that is an address (someone not named yet) is no name.
  const isNamed = (name: string) => (byName ? !name.includes('@') && parts(w).every(x => parts(plain(name)).includes(x)) : named(plain(name), words))
  const cards = words.length && !words.some(x => NOT_NAMES.has(x)) ? saved.filter(p => [p.name, ...p.also].some(isNamed)) : []
  const heard = knownPeople().filter(p => (byName ? isNamed(p.name) : [p.name, p.org ?? '', p.role ?? '', p.email].some(s => plain(s).includes(w))))
  // Named by the mail alone: their other addresses too, but where several share one (a family), the first's only, as savedAt.
  const covered = new Set(cards.flatMap(p => p.addresses))
  const holders = holdersOf(saved)
  for (const { email } of heard) {
    const card = covered.has(email.toLowerCase()) ? undefined : holders.get(email.toLowerCase())
    if (!card) continue
    cards.push(card)
    for (const a of card.addresses) covered.add(a)
  }
  const theirs = [...covered].filter(a => !ownAddresses().has(a))
  // Real mail's people are their addresses; the made-up ones have an id. Those not met in the mail last: a search takes only so many.
  const known = new Map(theirs.length ? knownPeople().map(p => [p.email.toLowerCase(), p.id]) : [])
  const met = theirs.flatMap(a => known.get(a) ?? [])
  const ids = [...new Set([...met, ...heard.map(p => p.id), ...theirs.filter(a => !known.has(a))])]
  if (!ids.length) return null
  // One person is said by their name, the one in the address book if they are there; several by what was typed.
  const names = [...new Set(cards.map(p => p.name)), ...heard.filter(p => !covered.has(p.email.toLowerCase())).map(p => p.name)]
  return { label: names.length === 1 ? names[0]! : titleCase(typed), ids }
}

/** What a search can ask for, a part at a time. */
export type Part = 'from' | 'has' | 'unread' | 'flagged' | 'since' | 'topic'

/** A search read: what it asks for, and which of its words (from 0, as spaces part them) say each part; `came`, those that only say it is mail that came ("sent"). */
export interface Reading {
  readonly filters: Filters
  readonly said: Readonly<Record<Part | 'came', ReadonlySet<number>>>
}

/** How many words are in [s]. */
const countOf = (s: string) => s.split(/\s+/).filter(Boolean).length

/**
 * The words of a search while it is read: `q`, what no rule has taken yet, lower case and between spaces; and beside it,
 * for each word in it, which of the words typed it is from.
 */
class Line {
  q: string
  private from: readonly (readonly number[])[]

  constructor(query: string) {
    const typed = query.toLowerCase().split(/\s+/).filter(Boolean)
    this.from = typed.map((_, i) => [i])
    this.q = ` ${typed.join(' ')} `
  }

  /** Full stops and commas are no more than spaces: "dogs, cats". Each word is still the one typed. */
  withoutStops() {
    const words = this.q.split(/\s+/).filter(Boolean).map(w => w.replace(/[?.,!]/g, ' '))
    this.from = words.flatMap((w, i) => Array.from({ length: countOf(w) }, () => this.from[i]!))
    this.q = ` ${words.join(' ')} `.replace(/\s+/g, ' ')
  }

  /** Puts [text] in place of `length` letters from `at`, a space first; gives the words typed that were there. */
  put(at: number, length: number, text: string): readonly number[] {
    // To the end of its word, so that each word is there whole or not at all.
    const rest = /\s$/.test(this.q.slice(at, at + length)) ? '' : /^\S*/.exec(this.q.slice(at + length))![0]
    const start = countOf(this.q.slice(0, at))
    const end = start + countOf(this.q.slice(at, at + length) + rest)
    const were = this.from.slice(start, end).flat()
    this.from = [...this.from.slice(0, start), ...Array.from({ length: countOf(text + rest) }, () => were), ...this.from.slice(end)]
    this.q = this.q.slice(0, at) + text + this.q.slice(at + length)
    return were
  }

  /** Puts what [text] makes of each match of [re], a global one of whole words, in its place: in one go, as a long text may have many. */
  replace(re: RegExp, text: (m: RegExpExecArray) => string) {
    const from: (readonly (readonly number[])[])[] = []
    let [q, at, word] = ['', 0, 0]
    for (const m of this.q.matchAll(re)) {
      const start = word + countOf(this.q.slice(at, m.index))
      const end = start + countOf(m[0])
      const instead = text(m)
      const were = this.from.slice(start, end).flat()
      from.push(this.from.slice(word, start), Array.from({ length: countOf(instead) }, () => were))
      q += this.q.slice(at, m.index) + instead
      ;[at, word] = [m.index + m[0].length, end]
    }
    this.q = q + this.q.slice(at)
    this.from = [...from, this.from.slice(word)].flat()
  }

  /** The words as they are, for `back`. */
  get now(): { readonly q: string; readonly from: readonly (readonly number[])[] } {
    return { q: this.q, from: this.from }
  }

  back({ q, from }: Line['now']) {
    this.q = q
    this.from = from
  }

  /** Each word left, with the words typed it is from. */
  left(): readonly (readonly [string, readonly number[]])[] {
    return this.q.split(/\s+/).filter(Boolean).map((w, i) => [w, this.from[i]!])
  }
}

/**
 * Plain words → filters. Whatever no rule takes is left as topic words. Stands in for Qwen3 4B (the address rule stays).
 * [saved]: who is in the person's address books.
 */
export const understand = (query: string, saved: readonly SavedPerson[] = []): Filters => reading(query, saved).filters

/** [understand], and which words say what: for changing one part of a search in its words (rule.ts, #766). */
export function reading(query: string, saved: readonly SavedPerson[] = []): Reading {
  const said: Record<Part | 'came', Set<number>> = { from: new Set(), has: new Set(), unread: new Set(), flagged: new Set(), since: new Set(), topic: new Set(), came: new Set() }
  const say = (part: Part | 'came', words: readonly number[]) => words.forEach(i => said[part].add(i))
  const line = new Line(query)
  let from: Filters['from']
  // "from:ada@example.org" (as Show mail from this sender writes it) or "from ada@example.org": that address
  // exactly, taken before the full stops in it are read as punctuation.
  const address = / from:? *([^\s@]+@[^\s@]+\.[^\s@]+?)[?.,!]?(?= )/.exec(line.q)
  if (address) {
    const email = address[1]!
    say('from', line.put(address.index, address[0].length, ' '))
    const ids = knownPeople().filter(p => p.email.toLowerCase() === email).map(p => p.id)
    // Real mail's people are their addresses, so one not met yet is still that address; your own are ME.
    from = { label: email, ids: ownAddresses().has(email) ? [ME] : ids.length ? ids : [email] }
  }
  line.withoutStops()
  const saysTheLast = / the last (?:week|month|year) /.test(line.q)
  const takeFor = (part: Part): Take => (re, ok = () => true) => {
    const m = re.exec(line.q)
    if (!m || !ok(m)) return null
    say(part, line.put(m.index, m[0].length, ' '))
    return m
  }
  // Before "sent" goes with who sent it: it says that a day is when the mail came.
  const came = DID_COME.test(line.q)
  // "sent by Ada" is "from Ada", whatever another "from" before it says ("from last week sent by Ada"); "sent by Friday",
  // "sent by email" and "sent by bank transfer" are not who.
  let by = 0
  if (!from) {
    const m = / (?:sent|written) by (?!bank transfer )((?:(?:the|a|an|my) )?)(\S+)(?=((?: \S+)?) )/.exec(line.q)
    if (m) {
      const [all, article, w, next] = [m[0], m[1]!, m[2]!, m[3]!]
      if (/^(me|myself)$/.test(w) || sendersNamed(w + next, saved, true) || sendersNamed(w, saved, true)) {
        by = m.index
        line.put(by, all.length, ` from ${article}${w}`)
      }
    }
  }
  // "from me": the mail you sent, not a name with "me" in it (James).
  if (!from && takeFor('from')(/ from (me|myself)(?= )/)) from = { label: 'Me', ids: [ME] }
  // "from a friend", "from my brother": the sender is the word after the article, not "a" (in every name).
  const f = from ? null : line.q.slice(by).match(/ from (?:(?:the|a|an|my) )?([\p{L}\p{M}&'’.-]+(?: [\p{L}\p{M}&'’.-]+)?)/u)
  if (f) {
    const words = f[1]!.split(' ')
    // Try the two words, then the first alone ("from marco about…").
    for (const w of [words.join(' '), words[0]!]) {
      const sender = sendersNamed(w, saved)
      if (sender) {
        // Only the sender's words go; a second word stays where it was, so "from tess this week" still reads "this week".
        const second = w === words.join(' ') ? '' : words.slice(1).join(' ')
        say('from', line.put(by + f.index!, f[0].length - (second ? second.length + 1 : 0), second ? '' : ' '))
        from = sender
        break
      }
    }
  }
  // "what did Ada send", "the pictures Ada sent": who it is from, where the words before the verb name someone.
  if (!from) {
    const name = "([\\p{L}\\p{M}&'’.-]+(?: [\\p{L}\\p{M}&'’.-]+)?)"
    const asked = new RegExp(` (?:did|has) ${name} (?:send|sent|write|written|say|said|ask|asked|want|email|emailed|reply|replied)(?= )`, 'u').exec(line.q)
    const told = asked ?? new RegExp(` ${name} (?:sent|wrote|emailed|replied)(?= )`, 'u').exec(line.q)
    if (told) {
      const words = told[1]!.split(' ')
      const last = words.at(-1)!
      // The two words, then the one beside the verb alone ("the pictures Ada sent"); "I sent": your own, but not "was I sent".
      const who = [...new Set([words.join(' '), last])].find(w => sendersNamed(w, saved, true))
      if (last === 'i' && words[0] !== 'was') from = { label: 'Me', ids: [ME] }
      else if (who) from = sendersNamed(who, saved, true)!
      if (from) {
        const first = who === words.join(' ') || words.length === 1 ? '' : words[0]!
        // The first word stays, from between "did" and the name.
        const at = told.index + told[0].indexOf(` ${told[1]!}`)
        const to = told.index + told[0].length
        const name = first ? at + 1 + first.length : at
        say('from', line.put(name, to - name, first ? '' : ' '))
        if (at > told.index) say('from', line.put(told.index, at - told.index, ''))
      }
    }
  }
  let has: Filters['has']
  const take = takeFor('has')
  if (take(/ (photos?|pictures?|pics|images?)( of| with)? /)) has = 'photo'
  else if (take(/ (pdfs?|documents?) /)) has = 'pdf'
  else if (take(/ (attachments?|files?) /)) has = 'attachment'
  const unread = Boolean(takeFor('unread')(/ (unread|new|haven['’]?t read) /))
  const flagged = Boolean(takeFor('flagged')(/ (flagged|important|starred) /))
  // A date and nothing else ("unread 5 June", "photos on 5 June") is the mail of that day.
  const asked = () => whenAsked(takeFor('since'), came || Boolean(from) || DATE_ALONE.test(line.q), SEVERAL_DATES.test(line.q))
  // "The pictures Ada sent last year": what was between them is taken out by now, and "the last year" is the one up to now.
  const the = saysTheLast ? null : / the(?= last (?:week|month|year) )/.exec(line.q)
  if (the) line.put(the.index, the[0].length, '')
  // "June last year" is that June. Where that isn't read as a date ("flight on 5 June last year"), the year still is.
  const typed = line.now
  withYear(line)
  const since = asked() ?? (line.back(typed), asked())
  const words = line.left().filter(([w]) => !STOP.has(w))
  const saysCame = ([w]: (typeof words)[number]) => Boolean(from || (since && came)) && CAME_WORDS.has(w)
  for (const word of words) say(saysCame(word) ? 'came' : 'topic', word[1])
  const topic = words.filter(w => !saysCame(w)).map(([w]) => w)
  // "Photos from June", "what came in June": nothing said that a month could be for, so it is when they came.
  const { names, ...when } = since ?? {}
  const isFor = names && !came && topic.length > 0
  const filters: Filters = {
    ...(from ? { from } : {}),
    ...(has ? { has } : {}),
    ...(unread ? { unread } : {}),
    ...(flagged ? { flagged } : {}),
    ...(since ? { since: isFor ? since : (when as typeof since) } : {}),
    topic,
  }
  return { filters, said }
}

/** Takes what a pattern finds out of the words, unless it isn't `ok`: then it stays. */
type Take = (re: RegExp, ok?: (m: RegExpMatchArray) => boolean) => RegExpMatchArray | null

// More than one space: a sender taken out from between leaves two ("in June from Ada Lindgren last year").
const MONTH_OF_YEAR = new RegExp(` ((?:${MONTHS.join('|')})(?: (?:the )?${DAY_OF_MONTH})?) +(?:of )?(last|this) year(?= )`, 'g')
const YEAR_THEN_MONTH = new RegExp(` (last|this) year in (${MONTHS.join('|')})(?= )`, 'g')
const BOTH_YEARS = new RegExp(` (?:(?:from|between) )?(?:last year ${JOINED} this year|this year (?:and|or) last year)(?= )`)

/** "June last year" and "last year in June" with the year's number, and "last year and this year" as since last year. */
function withYear(line: Line) {
  line.replace(YEAR_THEN_MONTH, m => ` in ${m[2]} ${m[1]} year`)
  line.replace(MONTH_OF_YEAR, m => ` ${m[1]} ${currentTime().getFullYear() - (m[2] === 'last' ? 1 : 0)}`)
  const both = BOTH_YEARS.exec(line.q)
  if (both) line.put(both.index, both[0].length, ' since last year')
}

/**
 * When the words say the mail came, which `take` takes out of them; `came`: they say that something
 * was sent or came, or who from, or nothing but a date, without which a day to come ("dinner on Sunday", "reply before Friday") isn't when it did.
 * Days, weeks (from Monday) and months are the reader's own, from midnight where they are: "last month" is all of
 * November, "yesterday" none of today. "In the last week" is the 7 days up to now, though.
 * `several`: they name more than one date, which stay words.
 */
function whenAsked(take: Take, came: boolean, several: boolean): Filters['since'] {
  const NOW = currentTime()
  /** Midnight, `n` days before today's (not 24 hours each: a day is 23 or 25 where the clocks change). */
  const day = (n: number) => new Date(NOW.getFullYear(), NOW.getMonth(), NOW.getDate() - n)
  const month = (n: number) => new Date(NOW.getFullYear(), n, 1)
  /** `at` until `until`, or with a word before it all since then or all before it: `said`, how the label goes on after that word. */
  const span = (word: string | undefined, label: string, at: Date, until?: Date, said = label): Filters['since'] =>
    word === 'before' ? { label: `Before ${said}`, at: new Date(0), until: at }
      : word && until ? { label: `Since ${said}`, at }
      : { label, at, ...(until ? { until } : {}) }
  const when = (words: string) => take(new RegExp(` (?:(since|after|before) )?${words}(?= )`))
  let m = take(/ day before yesterday(?= )/)
  if (m) return span(undefined, '2 days ago', day(2), day(1))
  if ((m = when('today'))) return span(m[1], 'Today', day(0), undefined, 'today')
  if ((m = when('yesterday'))) return span(m[1], 'Yesterday', day(1), day(0), 'yesterday')
  if ((m = when(`(\\d{1,3}|${NUMBERS.join('|')}) days? ago`))) {
    const n = NUMBERS.indexOf(m[2]!) + 1 || Number(m[2])
    return n === 1 ? span(m[1], 'Yesterday', day(1), day(0), 'yesterday') : span(m[1], `${n} days ago`, day(n), day(n - 1))
  }
  if ((m = when('(?:this|past|the last) week'))) return span(m[1], 'Last 7 days', day(7), undefined, 'the last 7 days')
  if ((m = when('(?:this|past|the last) month'))) return span(m[1], 'Last 30 days', day(30), undefined, 'the last 30 days')
  const monday = (NOW.getDay() + 6) % 7
  if ((m = when('last week'))) return span(m[1], 'Last week', day(monday + 7), day(monday), 'last week')
  if ((m = when('last month'))) {
    const at = month(NOW.getMonth() - 1)
    return span(m[1], titleCase(MONTHS[at.getMonth()]!), at, month(NOW.getMonth()))
  }
  // "This year's receipts" are those that came in it; last year's tax return, or one for last year, may have come since (#772).
  const within = '(?:(?:during|over|within|earlier) )?'
  if ((m = when(`${within}this year(?:['’]?s)?`))) return span(m[1], 'This year', month(0), undefined, 'this year')
  if ((m = when(`${within}(?:the last|the past|past) year`))) return span(m[1], 'Last 12 months', new Date(NOW.getFullYear() - 1, NOW.getMonth(), NOW.getDate()), undefined, 'the last 12 months')
  if ((m = when(`${within}(?<! (?:about|for) )last year`))) return span(m[1], 'Last year', new Date(NOW.getFullYear() - 1, 0, 1), month(0), 'last year')
  if (several) return undefined
  // After "about" or "for" it is what the mail is about: "what did Ada say about the party on Saturday", "tickets from Ada
  // for the match on Sunday". Looked for only once a day is found, or a long text pasted here would be slow.
  const notTopic = '(?<! (?:about|for) .*)'
  // A whole date, as a day of the week: with "since" or "from", or where something came; else it may be the match's.
  // No mail has come from a day that isn't, or that is still to come: those stay words ("31 June", "June 2027").
  let whole: Filters['since']
  const dated = ([, word, d1, m1, m2, d2, year]: RegExpMatchArray) => {
    const [date, inMonth] = [parseInt((d1 ?? d2)!), MONTHS.indexOf((m1 ?? m2)!)]
    /** That day of a year; "before" may be a day still to come, of a month that isn't. */
    const of = (y: number) => {
      const at = new Date(y, inMonth, date)
      return at.getMonth() === inMonth && (word === 'before' ? new Date(y, inMonth, 1) : at) <= NOW ? at : undefined
    }
    // With no year, the latest: 29 February is in one year of four, or of eight.
    const at = year ? of(Number(year)) : Array.from({ length: 9 }, (_, i) => of(NOW.getFullYear() - i)).find(Boolean)
    const label = [...(m1 ? [date, titleCase(m1)] : [titleCase(m2!), date]), ...(year ? [year] : [])].join(' ')
    whole = at && span(/since|after|before/.exec(word ?? '')?.[0], label, at, new Date(at.getFullYear(), inMonth, date + 1))
    return Boolean(whole)
  }
  take(new RegExp(` (since|from) ${DATE}(?= )`), dated) ??
    (came ? take(new RegExp(` (?:(on|after|before) )?${DATE}${notTopic}(?= )`), dated) : null)
  if (whole) return whole
  // Not a day with its date ("dinner on Sunday 5 June"), nor the first of several ("from Monday to Friday").
  const alone = `(?= )(?! (?:the )?\\d| (?:${MONTHS.join('|')}) | (?:to|till|until) (?:${DAYS.join('|')}) )`
  const d =
    take(new RegExp(` (since|from) (?:last )?(${DAYS.join('|')})${alone}`)) ??
    (came ? take(new RegExp(` (after|before|on|last) (?:last )?(${DAYS.join('|')})${notTopic}${alone}`)) : null)
  if (d) {
    // The latest one: today, if it is that day, unless it says last.
    const back = (NOW.getDay() - DAYS.indexOf(d[2]!) + 7) % 7
    const n = back === 0 && d[0].includes(' last ') ? 7 : back
    return span(/since|after|before/.exec(d[1]!)?.[0], titleCase(d[2]!), day(n), day(n - 1))
  }
  // "since June" is from June on; "in June", "for June", "from June", "during June", "June's" or "June" alone is the month.
  // A bare "may" is mostly the verb: that month needs its "in" (or for, since…) or its year. Not one of a whole date.
  const begun = (y: string | undefined, n = 0) => !y || new Date(Number(y), n, 1) <= NOW
  const monthBegun = (m: RegExpMatchArray) => begun(m[3], MONTHS.indexOf(m[2]!))
  const monthOf = (names: readonly string[]) => `(?<! ${DAY_OF_MONTH} (?:of )?)(${names.join('|')})(?! (?:the )?${DAY_OF_MONTH} )`
  m =
    (came ? take(new RegExp(` (before) ${monthOf(MONTHS)}(?: (${YEAR}))?${notTopic}(?= )`), monthBegun) : null) ??
    take(new RegExp(` (since|after|in|for|from|during|of) ${monthOf(MONTHS)}(?: (${YEAR}))?(?= )`), monthBegun) ??
    take(new RegExp(`(?<! before) ()${monthOf(MONTHS)} (${YEAR})(?= )`), monthBegun) ??
    take(new RegExp(`(?<! before) ()${monthOf(MONTHS.filter(n => n !== 'may'))}(?:['’]s)?(?= )(?! ${YEAR} )`))
  if (m) {
    const n = MONTHS.indexOf(m[2]!)
    // With no year, the latest one begun: a month after this one is last year's.
    const y = m[3] ? Number(m[3]) : NOW.getFullYear() - (n > NOW.getMonth() ? 1 : 0)
    const inIt = span(/since|after|before/.exec(m[1]!)?.[0], titleCase(m[2]!) + (m[3] ? ` ${m[3]}` : ''), new Date(y, n, 1), new Date(y, n + 1, 1))
    // "Invoice for November", "November invoice": the month it is for, or it came in. "In" and "during" say when it came.
    return inIt && /^(?:for|of|from|)$/.test(m[1]!) ? { ...inIt, names: monthNames(n, y) } : inIt
  }
  // A year only after a word that says when: "tax return 2024" and "for 2024" are what it is about.
  m = take(new RegExp(` (${came ? 'before|' : ''}since|after|in|from|during) (${YEAR})${notTopic}(?= )`), m => begun(m[2]))
  return m ? span(/since|after|before/.exec(m[1]!)?.[0], m[2]!, new Date(Number(m[2]), 0, 1), new Date(Number(m[2]) + 1, 0, 1)) : undefined
}

/** What mail calls month `n` of year `y`: its name, short too, and as dates and file names have it ("2026-11"). "May" alone is mostly the verb. */
const monthNames = (n: number, y: number): readonly string[] => {
  const name = MONTHS[n]!
  const iso = `${y} ${String(n + 1).padStart(2, '0')}`
  if (name === 'may') return ['for may', 'in may', 'of may', `may ${y}`, iso]
  return [name, name.slice(0, 3), ...(name === 'september' ? ['sept'] : []), iso]
}

/** How long before a month and after it mail that names it is taken to mean that one, not another year's: the service's Narrow.EARLIER and LATER. */
const EARLIER = 62 * 24 * 60 * 60 * 1000
const LATER = 270 * 24 * 60 * 60 * 1000

/** What a search asks for with a month's name taken as any time around it: for hits of the service, which has looked at what they say. */
export const aroundMonth = (filters: Filters): Filters => {
  const { since } = filters
  if (!since?.names || !since.until) return filters
  return { ...filters, since: { label: since.label, at: new Date(since.at.getTime() - EARLIER), until: new Date(since.until.getTime() + LATER) } }
}

/** Whether a text says one of a month's names, as whole words, whatever is between them. */
const says = (text: string, names: readonly string[]) =>
  names.some(n => new RegExp(`(?<![\\p{L}\\p{N}])${n.replace(' ', '[^\\p{L}\\p{N}]+')}(?![\\p{L}\\p{N}])`, 'iu').test(text))

/** Whether a time is in a since filter's span. */
export const inSpan = (t: Date, since: NonNullable<Filters['since']>) => t >= since.at && (!since.until || t < since.until)

/** Each word with a capital, and O'Neil's second, but not Mary's s. */
const titleCase = (s: string) => s.replace(/(?<![\p{L}\p{M}\p{N}])\p{L}(?!(?<=['’].)(?!\p{L}))/gu, c => c.toUpperCase())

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

/** Whether a message is from whom a search names: by one of your own addresses, from that one, not the others ME has. */
export const isFrom = (m: Message, from: NonNullable<Filters['from']>): boolean =>
  from.ids.includes(m.from) && (m.from !== ME || !ownAddresses().has(from.label) || m.header?.from?.email.toLowerCase() === from.label)

/** The messages of a thread with the sender and the date a search asks for, each with both. */
export const matching = (thread: Thread, filters: Filters): readonly Message[] =>
  thread.messages.filter(m => (!filters.from || isFrom(m, filters.from)) && (!filters.since || inSpan(new Date(m.at), filters.since)))

/** Whether [filters] look where [thread] is: Junk alone when searching there, else all but Junk and, unless asked, the Trash. */
export const searchedIn = (thread: Thread, filters: Filters): boolean =>
  filters.junk ? thread.mailbox === 'spam' : thread.mailbox !== 'spam' && (thread.mailbox !== 'trash' || Boolean(filters.trash))

/**
 * The threads that match, best first. `keep` names threads that stay in an unread search though they have
 * since been read (unreadStays.ts), so reading a result doesn't make it vanish.
 */
export function search(threads: readonly Thread[], filters: Filters, keep?: ReadonlySet<string>): Hit[] {
  const hits: Hit[] = []
  for (const thread of threads) {
    if (!searchedIn(thread, filters)) continue
    if (filters.unread && !thread.unread && !keep?.has(thread.id)) continue
    if (filters.flagged && !thread.flagged) continue
    const names = filters.since?.names
    const naming = names ? matching(thread, aroundMonth(filters)).filter(m => says([thread.subject, m.body, ...(m.attachments ?? []).map(a => a.name)].join(' '), names)) : []
    const inTime = matching(thread, filters)
    const messages = naming.length ? thread.messages.filter(m => naming.includes(m) || inTime.includes(m)) : inTime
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
    // Naming the month counts as a word of the topic does.
    if (naming.length) score += 2
    hits.push({ thread, score, matched, passage: bestPassage(messages, filters.topic) })
  }
  return hits.sort((a, b) => b.score - a.score || newestFirst(a.thread, b.thread))
}

/*
 * How results are shown, apart from how they are scored. Whatever scores them (the stand-in above, the service's
 * BM25, embeddings later), results come here as a score each, higher being better, and are shown as Apple Mail
 * shows them: a few Top hits, when some stand clearly above the rest, then every result: best first for a search with
 * words (its score counts how recent, #285), newest first without. The rule
 * compares scores within one set of results only, never with a number fixed beforehand, so a new scorer, on
 * whatever scale, plugs in unchanged.
 */

/** At most this many Top hits. */
export const TOP_HITS = 3
/** Fewer results than this fit on a screen, newest first, and have no Top hits: there is no "rest" to stand above. */
export const TOP_HITS_MIN_RESULTS = 4
/**
 * How far above the rest a Top hit stands: its modified z-score (Iglewicz and Hoaglin's), the distance from the
 * median score in robust standard deviations. 3.5 is their cut-off for an outlier: few results reach it by chance.
 */
export const TOP_HITS_Z = 3.5

/** Results as shown: the Top hits (best first; none when no result stands out) and every result (`sections`). */
export interface Sections<T> {
  readonly top: readonly T[]
  readonly all: readonly T[]
}

const median = (xs: readonly number[]): number => {
  const s = [...xs].sort((a, b) => a - b)
  const mid = s.length >> 1
  return s.length % 2 ? s[mid]! : (s[mid - 1]! + s[mid]!) / 2
}

/**
 * How far each score stands above the rest, in robust standard deviations: (score − median) / spread, the spread
 * being the median absolute deviation (× 1.4826, a standard deviation's worth for normal scores). When more than half
 * the scores are the same, that is 0, and the mean absolute deviation (× 1.2533) stands in, as Iglewicz and Hoaglin
 * advise; when every score is the same, nothing stands out (all 0). Unchanged by the scale or offset of the scores.
 * A score that is not a finite number (a scorer's 0/0) is left out of the measure and stands at 0.
 */
export function standOut(scores: readonly number[]): number[] {
  const known = scores.filter(Number.isFinite)
  if (!known.length) return scores.map(() => 0)
  const m = median(known)
  const dev = known.map(s => Math.abs(s - m))
  const mad = median(dev) * 1.4826
  const spread = mad > 0 ? mad : (dev.reduce((a, b) => a + b, 0) / dev.length) * 1.2533
  return scores.map(s => (spread > 0 && Number.isFinite(s) ? (s - m) / spread : 0))
}

/**
 * Scored results as sections: up to [TOP_HITS] Top hits, best first, each standing [TOP_HITS_Z] or more above the
 * rest (`standOut`), when there are at least [TOP_HITS_MIN_RESULTS] results and `ranked` (a search with words: one
 * by sender or date alone has nothing to rank); and every result, Top hits too: `ranked`, in the order given, best
 * first as the scorer ranked them, so a later page of the service's goes below the rows read (#285); else newest
 * first by `at` (ISO times), then the better score, then `id`, so equal dates keep one order from search to search.
 */
export function sections<T extends { readonly score: number }>(
  results: readonly T[],
  at: (r: T) => string,
  id: (r: T) => string,
  ranked = true,
): Sections<T> {
  const newest = (a: T, b: T) => at(b).localeCompare(at(a)) || b.score - a.score || id(a).localeCompare(id(b))
  const all = ranked ? [...results] : [...results].sort(newest)
  if (!ranked || results.length < TOP_HITS_MIN_RESULTS) return { top: [], all }
  const zs = standOut(results.map(r => r.score))
  const z = new Map(results.map((r, i) => [r, zs[i]!] as const))
  const top = all
    .filter(r => z.get(r)! >= TOP_HITS_Z)
    .sort((a, b) => b.score - a.score || newest(a, b))
    .slice(0, TOP_HITS)
  return { top, all }
}

/** Hits as sections (`sections`): by their thread's latest message, and its id. */
export const hitSections = (hits: readonly Hit[], ranked: boolean): Sections<Hit> =>
  sections(hits, h => latest(h.thread), h => h.thread.id, ranked)

/**
 * The count by the results: files in Media, else results, each once though a Top hit is also listed below
 * (`sections.all` holds every result once).
 */
export const foundLabel = (scope: string, files: number, found: Sections<unknown> | null): string =>
  scope === 'media' ? `${files} files` : `${found?.all.length ?? 0} found`

/** The filters as words, for the chips under the search field. */
export function chips(f: Filters): string[] {
  return [
    ...(f.from ? [`From: ${f.from.label}`] : []),
    ...(f.has ? [f.has === 'photo' ? 'Has photos' : f.has === 'pdf' ? 'Has PDFs' : 'Has attachments'] : []),
    ...(f.unread ? ['Unread'] : []),
    ...(f.flagged ? ['Flagged'] : []),
    ...(f.since ? [f.since.label] : []),
    ...(f.topic.length ? [`About: ${f.topic.join(' ')}`] : []),
    ...(f.trash ? ['Including Trash'] : []),
  ]
}

/** What a search that found nothing says: how to find more, of what was asked. With no topic there are no words to leave out. */
export const nothingFound = (f: Filters): string =>
  f.topic.length ? 'Nothing matches. Try fewer words.' : chips(f).length > 1 ? 'No mail matches all of these. Try fewer.' : 'No mail matches. Try another search.'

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
    const sentences = plainPreview(m.body)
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
  return last ? { text: plainPreview(last.body).replace(/\n+/g, ' ').replace(/^(Hi|Hey|Morning)[^,]*,\s*/i, '').slice(0, 160), from: last.from, at: last.at } : null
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
