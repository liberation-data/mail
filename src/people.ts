/*
 * Who to write to, as an address field suggests them while it is typed in (#152): from the Mail service, which knows
 * everyone in the mail (its contacts/), or the made-up mailbox's own people by the same rules. And the field's text:
 * which of its addresses is being typed, and how a person taken goes in. The field is plain text, as the service
 * reads it (Headers.splitList and mailbox): "Ada Lindqvist <ada@example.org>, bo@example.net".
 *
 * Kept without a DOM, so it can be tested alone; addressField.tsx draws it.
 */
import { currentTime, knownPeople, ME, person } from './data'
import type { Thread } from './data'
import { brandsOf, domainsOf, nameClaim, shownName } from './senderCheck'
import type { Brands } from './senderCheck'
import { SOURCE } from './source'
import { allThreads } from './store'

/** Someone to write to, their name as it may be shown. */
export interface Suggested {
  readonly name: string | null
  readonly email: string
  /** What else they are found by: a name that may not be shown or written ([suggested]), or another of someone's in an address book. */
  readonly unshown?: string
}

/** As many as are read at a glance: the service gives no more. */
const MOST = 6

/* ---- What was typed, looked for and marked: the service folds text the same way (ContactBook.kt, Folded) ---- */

/** Letters Unicode doesn't take apart. */
const LETTERS: Readonly<Record<string, string>> = { ß: 'ss', æ: 'ae', œ: 'oe', ø: 'o', ł: 'l', đ: 'd', ð: 'd', þ: 'th', ı: 'i', ς: 'σ' }

/** [s] with no case or accents, and for each of its UTF-16 units the place in [s] it came from. */
function folded(s: string): { text: string; from: number[] } {
  let text = ''
  const from: number[] = []
  let i = 0
  for (const c of s) {
    const plain = c.normalize('NFKD').replace(/\p{M}/gu, '').toLowerCase().normalize('NFD').replace(/\p{M}/gu, '')
    for (const p of plain) {
      const as = LETTERS[p] ?? p
      text += as
      for (let k = 0; k < as.length; k++) from.push(i)
    }
    i += c.length
  }
  return { text, from }
}

const isWord = (c: string | undefined) => c !== undefined && /[\p{L}\p{N}]/u.test(c)

/** What was typed, as words to look for: each with a letter or digit in it. */
const wordsOf = (typed: string) => folded(typed.slice(0, 200)).text.split(/\s+/).filter(w => /[\p{L}\p{N}]/u.test(w)).slice(0, 8)

/** Where [word] starts a word of [text], before [end]; -1: nowhere. */
function startOf(text: string, word: string, end = text.length): number {
  for (let i = text.indexOf(word); i >= 0 && i < end; i = text.indexOf(word, i + 1)) if (i === 0 || !isWord(text[i - 1]) || !isWord(word[0])) return i
  return -1
}

const SECOND = new Set(['ac', 'co', 'com', 'edu', 'gov', 'net', 'or', 'org'])
/** Where an address's ending starts (".com", ".co.uk"), which is no word of it: it would match everyone. */
function endingOf(address: string): number {
  const labels = address.slice(address.lastIndexOf('@') + 1).split('.')
  const n = labels.length > 2 && labels.at(-1)!.length === 2 && SECOND.has(labels.at(-2)!) ? 2 : 1
  return labels.length > n ? address.length - labels.slice(-n).join('.').length : address.length
}

/** Whether someone is who was [typed]: each word of it starts one of their name or address. */
export function isTyped({ name, email, unshown }: Suggested, typed: string): boolean {
  const words = wordsOf(typed)
  const called = folded(`${name ?? ''}\n${unshown ?? ''}`).text
  const address = folded(email).text
  return words.length > 0 && words.every(w => startOf(called, w) >= 0 || startOf(address, w, endingOf(address)) >= 0)
}

/** [text] in pieces, those that were [typed] marked. */
export function marked(text: string, typed: string, address = false): readonly { readonly text: string; readonly mark: boolean }[] {
  const { text: plain, from } = folded(text)
  const end = address ? endingOf(plain) : undefined
  const on = new Array<boolean>(text.length).fill(false)
  for (const word of wordsOf(typed)) {
    const i = startOf(plain, word, end)
    if (i < 0) continue
    // To the end of its last letter, with any accent written after it.
    const last = from[i + word.length - 1]!
    on.fill(true, from[i]!, from.find(f => f > last) ?? text.length)
  }
  const pieces: { text: string; mark: boolean }[] = []
  for (let i = 0; i < text.length; i++) {
    const piece = pieces.at(-1)
    if (piece?.mark === on[i]) piece!.text += text[i]
    else pieces.push({ text: text[i]!, mark: on[i]! })
  }
  return pieces
}

/* ---- The field's text ---- */

/** The part of a field being typed: from where to where it goes in the text, and what to look for. */
export interface Typing {
  readonly from: number
  readonly to: number
  readonly typed: string
}

/** Where each address of a field is, between its commas and semicolons: not those in quotes, comments or angle brackets. */
function parts(text: string): { from: number; to: number }[] {
  const found: { from: number; to: number }[] = []
  let from = 0
  let quoted = false
  let angle = false
  let comment = 0
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (quoted && c === '\\') i++
    else if (c === '"' && !comment) quoted = !quoted
    else if (quoted) continue
    else if (c === '(') comment++
    else if (c === ')' && comment) comment--
    else if (comment) continue
    else if (c === '<') angle = true
    else if (c === '>') angle = false
    else if (!angle && (c === ',' || c === ';')) {
      found.push({ from, to: i })
      from = i + 1
    }
  }
  return [...found, { from, to: text.length }]
}

/** What is being typed at [caret]: null in the middle of an address, after a whole one, or with nothing to look for. */
export function typingAt(text: string, caret: number): Typing | null {
  const part = parts(text).find(p => caret >= p.from && caret <= p.to)
  if (!part || text.slice(caret, part.to).trim()) return null
  const before = text.slice(part.from, caret)
  if (before.includes('>')) return null
  const typed = before.slice(before.lastIndexOf('<') + 1).replace(/["\\]/g, '').trim()
  if (!wordsOf(typed).length) return null
  return { from: part.from + before.length - before.trimStart().length, to: part.to, typed }
}

/** The addresses in a field, in lower case, but for the one being typed. */
export function addressesIn(text: string, but?: Typing): string[] {
  return parts(text)
    .filter(p => !but || p.to !== but.to)
    .map(p => text.slice(p.from, p.to))
    .map(p => (/<([^<>]*)>?\s*$/.exec(p)?.[1] ?? p).trim().toLowerCase())
    .filter(a => a.includes('@'))
}

/** "Ada Lindqvist <ada@example.org>", the name in quotes where it holds more than plain words: the service reads either. */
export const addressText = ({ name, email }: Suggested): string =>
  !name ? email : `${/^[\w !#$%&'*+/=?^`{|}~.-]+$/.test(name) ? name : `"${name.replace(/"/g, '\\"')}"`} <${email}>`

/** How [who] goes in: what replaces the text from where to where, and where the caret goes after it, past a comma. */
export function taking(text: string, at: Typing, who: Suggested): { readonly from: number; readonly to: number; readonly text: string; readonly caret: number } {
  const written = (at.from > 0 && !/\s/.test(text[at.from - 1]!) ? ' ' : '') + addressText(who)
  const next = /^[,;]\s*/.exec(text.slice(at.to))?.[0]
  return { from: at.from, to: at.to, text: next ? written : `${written}, `, caret: at.from + written.length + (next?.length ?? 2) }
}

/** A field as a message's line shows it: without the comma left after the last address. */
export const fieldShown = (text: string): string => text.trim().replace(/[\s,;]+$/, '')

/* ---- Who ---- */

const NO_BRANDS = brandsOf([])
/** The names of the domains mail came from, made again as more people are known. */
let made = { of: 0, brands: NO_BRANDS }
function brands(): Brands {
  const people = knownPeople()
  if (made.of !== people.length) made = { of: people.length, brands: brandsOf(domainsOf(people.map(p => p.email))) }
  return made.brands
}

/** Characters that show as nothing. */
const BLANK = /[\s\p{Cf}\p{M}\u115F\u1160\u2800\u3164\uFFA0]/gu

/**
 * Someone as they may be shown and written to: without a name that is the address again, that doesn't show, or that names
 * another address, domain or one of [known] (senderCheck.ts), which would have a person write to someone they didn't mean.
 * [saved]: the name is the person's own for them, from their address book, so it may name what it likes but another address.
 */
export function suggested(name: string | null | undefined, email: string, known = NO_BRANDS, saved = false): Suggested {
  const plain = shownName(name ?? '').replace(/[\p{Cc}\\]+/gu, ' ').replace(/\s+/g, ' ').trim()
  if (!plain.replace(BLANK, '') || plain.toLowerCase() === email.toLowerCase()) return { name: null, email }
  const claim = nameClaim(plain, email, known)
  return claim && (!saved || claim.kind === 'address') ? { name: null, email, unshown: plain } : { name: plain, email }
}

/** Who to suggest for what was [typed], the best first, but for those of [not] (in the field already). None when it can't be told. */
export async function suggestPeople(typed: string, not: readonly string[], signal?: AbortSignal, fetcher: typeof fetch = fetch): Promise<readonly Suggested[]> {
  if (SOURCE === 'fake') return peopleIn(allThreads(), typed, not)
  try {
    const res = await fetcher(`/api/people?${new URLSearchParams({ q: typed, not: not.join(',') })}`, { signal })
    if (!res.ok) return []
    const { people } = (await res.json()) as { people: readonly { name: string | null; email: string; saved?: boolean; foundBy?: string | null }[] }
    return people.map(p => {
      const who = suggested(p.name, p.email, brands(), p.saved)
      return p.foundBy ? { ...who, unshown: `${who.unshown ?? ''} ${p.foundBy}`.trim() } : who
    })
  } catch {
    // No service, or another letter typed meanwhile.
    return []
  }
}

/** Addresses no one reads, or that stand for a whole list: the service's own (MailContacts.kt, Automated). */
export function automated(email: string): boolean {
  const at = email.lastIndexOf('@')
  const local = email.slice(0, at)
  return (
    /(^|[-_.+])(no|not|do[-_.]?not|dont|never)[-_.]?(reply|respond)/.test(local) ||
    /^(bounces?|mailer-daemon|postmaster|majordomo|listserv|notifications?|unsubscribe)([-_.+]|$)/.test(local) ||
    /^(owner-|reply\+)|-(bounces?|request|owner|unsubscribe|subscribe)(\+|$)|=/.test(local) ||
    /^(lists?|bounces?|groups)\.|(^|\.)googlegroups\.com$/.test(email.slice(at + 1))
  )
}

/** The made-up mailbox's people, by the service's rules: who was written to first, then often and lately. */
export function peopleIn(threads: readonly Thread[], typed: string, not: readonly string[] = [], now = currentTime().getTime()): readonly Suggested[] {
  const known = new Map<string, { written: number; heard: number; last: number; heardLast: number }>()
  const of = (id: string) => {
    let k = known.get(id)
    if (!k) known.set(id, (k = { written: 0, heard: 0, last: 0, heardLast: 0 }))
    return k
  }
  for (const t of threads) {
    for (const m of t.messages) {
      const at = Date.parse(m.at)
      if (m.from === ME) {
        for (const id of m.to) {
          const k = of(id)
          k.written++
          k.last = Math.max(k.last, at)
        }
      } else if (!t.quiet) {
        const k = of(m.from)
        k.heard++
        k.heardLast = Math.max(k.heardLast, at)
      }
    }
  }
  const holds = (id: string) => isTyped(person(id), typed)
  const worth = (k: { written: number; heard: number; last: number; heardLast: number }) =>
    Math.log(1 + (k.written || k.heard)) / (1 + Math.max(0, now - (k.written ? k.last : k.heardLast)) / 86_400_000 / 90)
  const found = [...known]
    .filter(([id, k]) => id !== ME && person(id).email && !not.includes(person(id).email.toLowerCase()) && (k.written > 0 || !automated(person(id).email)) && holds(id))
    .sort(([, a], [, b]) => Number(b.written > 0) - Number(a.written > 0) || worth(b) - worth(a))
    .map(([id]) => id)
  const me = person(ME).email
  return (found.length ? found.slice(0, MOST) : me && !not.includes(me.toLowerCase()) && holds(ME) ? [ME] : []).map(id => suggested(person(id).name, person(id).email))
}
