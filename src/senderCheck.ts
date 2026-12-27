/*
 * When a sender's address shows beside their name unasked. Names stay names in the reader (as Apple Mail's smart
 * addresses), with the address a hover, click or key away on the sender card; but a name can be made to look like
 * someone else's, and then the address must be in front of the reader, not behind a card. Two rules:
 *
 *  (a) the display name holds an address that isn't the one the mail came from ("support@harbourbank.example"
 *      <x@elsewhere.example>): always;
 *  (b) the display name names a domain that isn't the sender's ("harbourbank.example"), or is the name of a domain
 *      mail has come from before (a brand: "Harbour Bank" for harbourbank.example) while the sender's domain is
 *      another: only for a first-time sender, with no earlier mail here. A sender you have mail from already is one
 *      you have seen; a company writing from two domains is common, and would otherwise be flagged every time.
 *
 * Kept pure (no store, no DOM) so the rules can be tested on their own; the reader supplies the domains known and
 * whether the sender is new.
 */

import { CONFUSABLES } from './confusables'

/** Why the address shows: what the name claims that the address doesn't bear out. `named`: what the name named. */
export type Claim =
  | { readonly kind: 'address'; readonly named: string }
  | { readonly kind: 'domain'; readonly named: string }
  | { readonly kind: 'brand'; readonly named: string }

/**
 * Characters that look like ASCII ones, by Unicode's own list (UTS #39 confusables, generated into confusables.ts):
 * Cyrillic а for a, Armenian օ for o, Arabic-Indic ١ for l, 0 for O, m as rn. Only for matching a name against
 * brands: an address is compared as it is (its domain in ASCII), so a look-alike domain never passes for the real one.
 */
const LOOKALIKE: ReadonlyMap<string, string> = new Map(
  Object.entries(CONFUSABLES).flatMap(([to, from]) => [...from].map(c => [c, to] as const)),
)

/** Digits and signs that pass for letters in a name ("Harbour Bank$", "S3curity") though Unicode lists them as no look-alike. */
const STAND_INS: Readonly<Record<string, string>> = { '3': 'e', '5': 's', '$': 's', '@': 'a' }

/** Each character as the one it looks like (one pass of the table: its targets are ASCII, so none is mapped again). */
const mapLookalikes = (s: string) => {
  let out = ''
  for (const c of s) out += LOOKALIKE.get(c) ?? c
  return out
}

/** UTS #39's skeleton: decomposed, each character mapped to what it looks like, decomposed again. */
export const skeleton = (s: string): string => mapLookalikes(s.normalize('NFD')).normalize('NFD')

/**
 * A display name as shown: without the controls that turn text around (U+202E and kin), with which
 * "paypal\u202Emoc." would show as "paypal.com". A right-to-left name needs none of them to show right.
 */
export const shownName = (name: string): string => name.replace(/[\u202A-\u202E\u2066-\u2069]/gu, '')

/** Full stops other scripts write ("。"), and what Unicode lists as looking like one: the same dot, for matching. */
const DOTS = new RegExp(`[\u3002\uFF0E\uFF61${CONFUSABLES['.'] ?? ''}]`, 'gu')
const dots = (s: string) => s.replace(DOTS, '.')

/**
 * Text folded for matching names against brands: the skeleton (look-alikes), compatibility forms, case, accents, and
 * letters that read alike in a sans face. The skeleton is taken before compatibility forms as well as after, since
 * NFKC turns some look-alikes into other letters (ſ, like an f, into s; ϲ, like a c, into ς); and again after lower
 * case, for a capital whose look-alike is only listed for its small form. Brand keys and names fold the same way.
 */
export function fold(s: string): string {
  // Stand-ins after the skeleton, so what looks like a 3 (Cyrillic З) reads as an ASCII 3 does.
  const once = skeleton(dots(skeleton(s).normalize('NFKC'))).replace(/[35$@]/g, c => STAND_INS[c]!)
  // i as l: a capital I is an l in many faces ("PayPaI"), and an l or 1 an I ("lntel", "1ntel"); vv as w, cl as d.
  return skeleton(once.toLowerCase()).toLowerCase().replace(/\p{M}/gu, '').replace(/i/g, 'l').replace(/vv/g, 'w').replace(/cl/g, 'd')
}

/** Words a sender adds to a brand's name ("Harbour Bank Security", "GitForge Notifications"): not part of it. */
const GENERIC = new Set(
  ('team support security secure alert alerts service services notification notifications noreply no reply donotreply ' +
    'billing account accounts customer customers care help helpdesk info admin official online mail email the via from ' +
    'inc ltd llc pty co corp limited department dept desk centre center')
    .split(' ')
    // Folded as the names they're taken from are: "team" is "tearn" (m looks like rn).
    .map(fold),
)

/** A domain in ASCII (IDNA: Unicode letters as punycode, fullwidth as plain), lower case; null when it isn't one. */
export function asciiDomain(domain: string): string | null {
  const d = domain.trim().replace(/\.$/, '')
  if (!d || /[\s/@:?#[\]\\]/.test(d)) return null
  try {
    const host = new URL(`http://${d}`).hostname
    return host.includes('.') ? host : null
  } catch {
    return null
  }
}

/** Second-level labels under a country's code that are a suffix, not a name: harbourbank.com.au is one domain. */
const SECOND_LEVEL = new Set(['com', 'net', 'org', 'edu', 'gov', 'co', 'ac', 'or', 'ne', 'go', 'mil', 'ltd', 'plc', 'sch', 'nom', 'id', 'asn'])

/**
 * The domain someone registered: mail.harbourbank.example is harbourbank.example, alerts.bank.com.au is
 * bank.com.au. A short rule rather than the whole public-suffix list: good enough to tell one sender's domain from
 * another's, which is all it is for.
 */
export function registrable(domain: string): string {
  const labels = domain.split('.')
  const n = labels.length
  const take = n >= 3 && labels[n - 1]!.length === 2 && SECOND_LEVEL.has(labels[n - 2]!) ? 3 : 2
  return labels.slice(-take).join('.')
}

/** An address split and normalised: its local part as typed (compatibility forms, lower case), its domain in ASCII. */
function parseAddress(address: string): { local: string; domain: string } | null {
  const at = address.lastIndexOf('@')
  if (at <= 0) return null
  const domain = asciiDomain(address.slice(at + 1))
  return domain ? { local: address.slice(0, at).normalize('NFKC').toLowerCase(), domain } : null
}

/** Endings a domain named in a display name has: the common ones and any country's, plus this app's made-up ones. */
const ENDINGS = new Set(['com', 'net', 'org', 'info', 'biz', 'io', 'ai', 'app', 'dev', 'xyz', 'online', 'site', 'shop', 'top', 'club', 'live', 'email', 'edu', 'gov', 'mil', 'int', 'example', 'test'])

/**
 * Whether a label ends a domain named in a display name: a common ending, or a country's two letters after a name
 * of two or more ("M.Sc" after a person's name is a degree, not a domain).
 */
const endsDomain = (label: string, before: string | undefined) => {
  const ending = label.toLowerCase()
  return ENDINGS.has(ending) || ending.startsWith('xn--') || (/^[a-z]{2}$/.test(ending) && (before ?? '').length > 1)
}

/** A brand's key: its letters and digits, folded. "Harbour-Bank" and "Hаrbour Bank" (Cyrillic а) are "harbourbank". */
const key = (s: string) => fold(s).replace(/[^\p{L}\p{N}]/gu, '')

/** The brand a domain stands for: its registered name's first label ("harbourbank" for alerts.harbourbank.example). */
const brandOf = (domain: string) => key(registrable(domain.toLowerCase()).split('.')[0] ?? '')

/** Brands by key, each with the registered domains that bear it: from the domains mail has come from. */
export type Brands = ReadonlyMap<string, ReadonlySet<string>>

/** The brands of these domains (each sender's domain mail has come from). Built once for many names. */
export function brandsOf(domains: Iterable<string>): Brands {
  const brands = new Map<string, Set<string>>()
  for (const d of domains) {
    const ascii = asciiDomain(d)
    if (!ascii) continue
    const k = brandOf(d)
    // Very short names ("ab.example") match too many display names to mean anything.
    if (k.length < 4) continue
    let set = brands.get(k)
    if (!set) brands.set(k, (set = new Set()))
    set.add(registrable(ascii))
  }
  return brands
}

/** The domain of each address, for `brandsOf`. */
export const domainsOf = (addresses: Iterable<string>): string[] => [...addresses].map(a => a.slice(a.lastIndexOf('@') + 1)).filter(Boolean)

/**
 * [s] without the characters at its end that [drop] says go, each a UTF-16 unit: as /[x]+$/ drops them, but in one pass.
 * That pattern is tried at each place of a long run of them and fails there when something else comes after, so a name
 * drawn on a token at each render (people.ts, shownAs) would take time that grows as its square (#671).
 */
export function withoutEnd(s: string, drop: (c: string) => boolean): string {
  let to = s.length
  while (to > 0 && drop(s[to - 1]!)) to--
  return s.slice(0, to)
}

const LETTER_OR_DIGIT = /[\p{L}\p{N}]/u
/** The character (code point) of [s] that starts at [i]; [pointBefore]: the one that ends just before [end]. */
const pointAt = (s: string, i: number): string => String.fromCodePoint(s.codePointAt(i)!)
const pointBefore = (s: string, end: number): string => {
  const low = s.charCodeAt(end - 1)
  const high = end >= 2 ? s.charCodeAt(end - 2) : 0
  return low >= 0xdc00 && low <= 0xdfff && high >= 0xd800 && high <= 0xdbff ? s.slice(end - 2, end) : s[end - 1]!
}

/**
 * [word] without what isn't a letter or digit at either end, as /^[^\p{L}\p{N}]+|[^\p{L}\p{N}]+$/gu drops it, but in
 * one pass: that pattern's second half takes a long run of signs inside a word time that grows as its square (#671).
 */
export function wordOf(word: string): string {
  let from = 0
  while (from < word.length) {
    const c = pointAt(word, from)
    if (LETTER_OR_DIGIT.test(c)) break
    from += c.length
  }
  let to = word.length
  while (to > from) {
    const c = pointBefore(word, to)
    if (LETTER_OR_DIGIT.test(c)) break
    to -= c.length
  }
  return word.slice(from, to)
}

/**
 * What a display name claims that its address doesn't bear out, or null. Rule (a), an address in the name, stands
 * alone; the others are rule (b), shown only for a first-time sender (`showsAddress`).
 */
export function nameClaim(name: string | null | undefined, address: string, brands: Brands): Claim | null {
  const sender = parseAddress(address)
  if (!name || !sender) return null
  // Invisible characters (zero-width spaces, soft hyphens, direction marks) dropped: "paypal\u200B.com" is paypal.com.
  const visible = name.replace(/\p{Cf}/gu, '')
  const said = dots(visible.normalize('NFKC'))

  // (a) An address in the name that isn't the sender's. A mailing list naming its poster by address
  // ("'ada@example.org' via Northwind Dev", as Google Groups and Mailman write it) is a list's ordinary mail: that
  // is rule (b)'s, for a first-time sender only, so a list mailed from before doesn't show it on every post.
  let via: Claim | null = null
  // Each run between separators with an @ inside it (found run by run, so a long name takes linear time).
  for (const m of said.matchAll(/[^\s<>()[\]"',;:]+/gu)) {
    if (!/^.+@.+$/su.test(m[0])) continue
    const named = withoutEnd(m[0], c => c === '.')
    const other = parseAddress(named)
    // "Sam@Home" names no address.
    if (!other) continue
    if (other.local === sender.local && other.domain === sender.domain) continue
    if (!/^['"]?\s+via\s/iu.test(said.slice(m.index + m[0].length))) return { kind: 'address', named }
    via ??= { kind: 'domain', named }
  }

  const own = registrable(sender.domain)
  // (b) A domain named in the name ("PayPal.com", "www.harbourbank.example/login") that isn't the sender's, or one in
  // front of the sender's own ("paypal.com.secure-login.example" from secure-login.example).
  for (const word of said.split(/\s+/)) {
    if (word.includes('@')) continue
    const bare = wordOf(word).replace(/^[a-z]+:\/\//i, '').replace(/[/?#].*$/, '')
    if (!/^[\p{L}\p{N}-]+(\.[\p{L}\p{N}-]+)+$/u.test(bare)) continue
    const labels = bare.split('.')
    if (!endsDomain(labels.at(-1)!, labels.at(-2))) continue
    const ascii = asciiDomain(bare)
    if (!ascii) continue
    if (registrable(ascii) !== own) return { kind: 'domain', named: bare.toLowerCase() }
    const hosts = ascii.split('.')
    for (let k = 2; k <= hosts.length - own.split('.').length; k++) {
      if (!endsDomain(hosts[k - 1]!, hosts[k - 2])) continue
      const front = registrable(hosts.slice(Math.max(0, k - 3), k).join('.'))
      if (front !== own) return { kind: 'domain', named: front }
    }
  }

  // (b) The name, less words like Support or Team, is a brand mail came from on another domain. The sender's own
  // domain bearing the same name (a company's second domain) is no claim; a look-alike of it is (compared unfolded).
  // Folded from the name as written, not as NFKC left it: fold takes the skeleton first (ſ for f).
  const k = fold(visible).split(/[^\p{L}\p{N}]+/u).filter(w => w && !GENERIC.has(w)).join('')
  const bearers = k.length >= 4 ? brands.get(k) : undefined
  if (bearers && !bearers.has(own)) {
    // The sender's domain bearing the very name of one of the brand's (harbourbank.com.au, harbour-bank.test,
    // bücher.test for bücher.example): compared in ASCII, hyphens aside, so a look-alike (hаrbourbank.example with a
    // Cyrillic а, rnicrosoft.example for microsoft) is no such domain.
    const label = (domain: string) => domain.split('.')[0]!.replace(/-/g, '')
    if (![...bearers].some(b => label(b) === label(own))) return { kind: 'brand', named: [...bearers][0]! }
  }
  return via
}

/** Whether the address shows beside the name: rule (a) always, rule (b) for a first-time sender only. */
export const showsAddress = (claim: Claim | null, firstTime: boolean | undefined): boolean =>
  claim !== null && (claim.kind === 'address' || firstTime === true)

/** Whether a claim needs to know if the sender is new before it can show (rule b). */
export const needsHistory = (claim: Claim | null): boolean => claim !== null && claim.kind !== 'address'
