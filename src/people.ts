/*
 * Who to write to, as an address field suggests them while it is typed in (#152): from the Mail service, which knows
 * everyone in the mail (its contacts/), or the made-up mailbox's own people by the same rules. And the field's text:
 * how a person taken is written. A field is text, as the service reads it (Headers.splitList and mailbox): "Ada
 * Lindqvist <ada@example.org>, bo@example.net", each of its entries a token (addressField.tsx, #671).
 *
 * Kept without a DOM, so it can be tested alone; addressField.tsx draws it.
 */
import { currentTime, knownPeople, ME, person } from './data'
import type { Thread } from './data'
import { folded, startOf, wordsOf } from './folded'
import { brandsOf, domainsOf, nameClaim, shownName, withoutEnd } from './senderCheck'
import type { Brands } from './senderCheck'
import { pictureFrom } from './pictureUrls'
import { SOURCE } from './source'
import { allThreads } from './store'

/** Someone to write to, their name as it may be shown. */
export interface Suggested {
  readonly name: string | null
  readonly email: string
  /** What else they are found by: a name that may not be shown or written ([suggested]), or another of someone's in an address book. */
  readonly unshown?: string
  /** What of theirs was typed, where nothing else shown of them says why they are here: "Anna Berg", for Mum. */
  readonly foundBy?: string
  /** Their photo in the address books (#481): where it is served, or the made-up one. */
  readonly photo?: string
}

/** As many as are read at a glance: the service gives no more. */
const MOST = 6

/* ---- What was typed, looked for (folded.ts) ---- */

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

/* ---- The field's text ---- */

/** "Ada Lindqvist <ada@example.org>", the name in quotes where it holds more than plain words: the service reads either. */
export const addressText = ({ name, email }: Suggested): string =>
  !name ? email : `${/^[\w !#$%&'*+/=?^`{|}~.-]+$/.test(name) ? name : `"${name.replace(/"/g, '\\"')}"`} <${email}>`

/**
 * A field as a message's line shows it: without the comma left after the last address. Space, `,` and `;` dropped from
 * the end one at a time, as /[\s,;]+$/ drops them but in one pass: that pattern takes a long run of them typed before
 * more text time that grows as its square (#671).
 */
const END = /[\s,;]/
export const fieldShown = (text: string): string => withoutEnd(text.trim(), c => END.test(c))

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

/** The name a token shows for [name] at [email] (#671), by the rules a suggestion's is: null where it may not be shown. */
export const shownAs = (name: string | null, email: string): string | null => suggested(name, email, brands()).name

/** Who to suggest for what was [typed], the best first, but for those of [not] (in the field already). None when it can't be told. */
export async function suggestPeople(typed: string, not: readonly string[], signal?: AbortSignal, fetcher: typeof fetch = fetch): Promise<readonly Suggested[]> {
  if (SOURCE === 'fake') return peopleIn(allThreads(), typed, not)
  try {
    const res = await fetcher(`/api/people?${new URLSearchParams({ q: typed, not: not.join(',') })}`, { signal })
    if (!res.ok) return []
    const { people } = (await res.json()) as { people: readonly { name: string | null; email: string; saved?: boolean; foundBy?: string | null; foundBySaved?: boolean; photo?: string | null }[] }
    return people.map(p => {
      const photo = pictureFrom(p.photo)
      const who = { ...suggested(p.name, p.email, brands(), p.saved), ...(photo ? { photo } : {}) }
      if (!p.foundBy) return who
      // Shown by the rules a name is: one their mail gave them may not pass for someone else's.
      const foundBy = suggested(p.foundBy, p.email, brands(), p.foundBySaved).name
      return { ...who, unshown: `${who.unshown ?? ''} ${p.foundBy}`.trim(), ...(who.name && foundBy ? { foundBy } : {}) }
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
    // A sender in Junk is no one to write to.
    if (t.mailbox === 'spam') continue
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
  return (found.length ? found.slice(0, MOST) : me && !not.includes(me.toLowerCase()) && holds(ME) ? [ME] : []).map(id => {
    const { name, email, photo } = person(id)
    return { ...suggested(name, email), ...(photo ? { photo } : {}) }
  })
}
