/*
 * The rule a To, Cc or Bcc field is read by before a message goes (#235): the Mail service's own, mirrored here so Compose
 * can say which entry isn't an address before its window closes. The service's check (Addresses.parse, Outgoing.kt,
 * with Headers.splitList and Headers.mailbox) stays the last word; this one only says it sooner. The two are held
 * together by one table of cases, service/src/test/resources/address-cases.json, that both tests read
 * (addresses.test.ts, AddressCasesTest.kt): a change to either rule that the table doesn't follow fails one of them.
 * Beyond its cases, 5,000 fields made alike on both sides from address-fuzz.json are held to the service's reading of
 * each (addressFuzz.test.ts, AddressFuzzTest.kt, #776): docs/ARCHITECTURE.md says how to write it again.
 */

/** Kotlin's Char.isWhitespace, which the service trims by: JavaScript's \s has U+FEFF and lacks U+001C to U+001F. */
const SPACE = /[\t\n\v\f\r\x1c-\x1f\p{Zs}\u2028\u2029]/u
/**
 * Marks that don't show, copied with an address (#776), Headers.UNSEEN: the soft hyphen, the Arabic letter mark, the
 * Mongolian vowel separator, the zero-width space, non-joiner and joiner, the left-to-right and right-to-left marks, the
 * word joiner and the invisible operators, and the byte order mark. At an entry's or an address's ends they are space.
 */
const UNSEEN = '\u00ad\u061c\u180e\u200b\u200c\u200d\u200e\u200f\u2060\u2061\u2062\u2063\u2064\ufeff'
/** Quote marks an address is copied in (#776), Headers.QUOTES: straight, curly, low, angle, corner and full-width. */
const QUOTES = '\'"\u2018\u2019\u201a\u201b\u201c\u201d\u201e\u201f\u00ab\u00bb\u2039\u203a\u300c\u300d\u300e\u300f\u301d\u301e\u301f\uff02\uff07'
const blank = (c: string): boolean => SPACE.test(c) || UNSEEN.includes(c)
const trim = (s: string): string => {
  let from = 0
  let to = s.length
  while (from < to && blank(s[from]!)) from++
  while (to > from && blank(s[to - 1]!)) to--
  return s.slice(from, to)
}
/** [s] without its space, then without the quote marks and marks that don't show at its ends (#776): a space inside the quotes stays. */
const bare = (s: string): string => {
  s = trim(s)
  const off = (c: string) => UNSEEN.includes(c) || QUOTES.includes(c)
  let from = 0
  let to = s.length
  while (from < to && off(s[from]!)) from++
  while (to > from && off(s[to - 1]!)) to--
  return s.slice(from, to)
}

/** Whether [s] begins with a mail link's scheme, in any case: `mailto:` (RFC 6068). */
const isMailto = (s: string): boolean => s.slice(0, 7).toLowerCase() === 'mailto:'

/**
 * The address of a mail link, [link] after its `mailto:` (#776): up to its `?`, whose subject, cc, bcc and body are never
 * read (no one is added that the field doesn't show), with its %-escapes read as UTF-8. Null for an escape that isn't
 * one, or for one that makes a control character (a line break, NUL): no address has one, and none goes into a header.
 * A comma escaped in it is read as one, so it isn't an address.
 */
function mailtoAddress(link: string): string | null {
  const q = link.indexOf('?')
  const to = q < 0 ? link : link.slice(0, q)
  try {
    const address = decodeURIComponent(to)
    return /\p{Cc}/u.test(address) ? null : address
  } catch {
    return null
  }
}

/**
 * Bidi embeddings, overrides and isolates: they reorder text as it is shown, so an address could be shown as another
 * (#776). An entry with one anywhere, name or address, isn't an address (Addresses.REORDERS).
 */
const REORDERS = /[\u202a-\u202e\u2066-\u2069]/

/**
 * The one scanner of an address list (#671), Headers.splitList's: entries part at top-level commas and semicolons (and a
 * group's `:`), never inside quotes (where `\\` escapes), `<…>` or `(comments)`, which nest. The field's tokens, what
 * Compose and the service read, and whether text being typed is still open all come from it, so they can't differ.
 * [lines]: a line break at top level parts entries too, as a list pasted from another mail app does. [closers]: what
 * closes the quote and brackets left open at the end, '' for none.
 */
function scan(value: string, lines = false): { readonly entries: string[]; readonly closers: string } {
  const out: string[] = []
  let cur = ''
  let quoted = false
  let escaped = false
  let angle = 0
  let comment = 0
  // Whether cur holds an '@': kept as it grows, as looking for one at every ':' takes a long paste quadratic time.
  let at = false
  // Whether cur is a mail link: its scheme looked for once, so a long paste of colons after it isn't quadratic either.
  let link = false
  for (let i = 0; i < value.length; i++) {
    const c = value[i]!
    if (c === '@' || (quoted && c === '\\' && value[i + 1] === '@')) at = true
    if (quoted && c === '\\') {
      if (i + 1 < value.length) cur += c + value[++i]!
      else {
        cur += c
        escaped = true
      }
    } else if (c === '"' && comment === 0) {
      quoted = !quoted
      cur += c
    } else if (quoted) cur += c
    else if (c === '(') {
      comment++
      cur += c
    } else if (c === ')' && comment > 0) {
      comment--
      cur += c
    } else if (comment > 0) cur += c
    else if (c === '<') {
      angle++
      cur += c
    } else if (c === '>' && angle > 0) {
      angle--
      cur += c
    } else if (angle > 0) cur += c
    // A group's display name ends at ':' (when no '@' came yet), and the group at ';'.
    // A mail link's `mailto:` is no group: its entry keeps it, so its `?…` and %-escapes are read as a link's (#776).
    else if (c === ':' && !at) {
      link ||= isMailto(`${bare(cur)}:`)
      cur = link ? cur + c : ''
    } else if (c === ',' || c === ';' || (lines && (c === '\n' || c === '\r'))) {
      out.push(cur)
      cur = ''
      at = false
      link = false
    } else cur += c
  }
  out.push(cur)
  // A quote opens only outside comments; a comment may open inside `<…>`: so the quote first, then comments, then `>`.
  const closers = (quoted ? (escaped ? '\\"' : '"') : '') + ')'.repeat(comment) + '>'.repeat(angle)
  return { entries: out.map(trim).filter(s => s !== ''), closers }
}

/** The last [ch] in [text] outside double quotes, or -1. */
function lastOutsideQuotes(text: string, ch: string): number {
  let quoted = false
  let found = -1
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (c === '"' && (i === 0 || text[i - 1] !== '\\')) quoted = !quoted
    else if (c === ch && !quoted) found = i
  }
  return found
}

/**
 * [text] without its `(comments)`, each from a `(` to the next `)`, as /\([^)]*\)/g drops them, but in one pass: that
 * pattern takes text of many `(` and no `)`, typed and read at each render, quadratic time.
 */
function withoutComments(text: string): string {
  let out = ''
  let from = 0
  for (let open = text.indexOf('('); open >= 0; open = text.indexOf('(', from)) {
    const close = text.indexOf(')', open)
    if (close < 0) break
    out += text.slice(from, open)
    from = close + 1
  }
  return out + text.slice(from)
}

/** Headers.mailbox's address: of `Name <addr>`, `<addr>`, `addr` or `addr (Name)`, lowercased; null for none. */
function mailbox(text: string): string | null {
  const lt = lastOutsideQuotes(text, '<')
  let raw: string
  if (lt >= 0) {
    const gt = text.indexOf('>', lt)
    raw = text.slice(lt + 1, gt > lt ? gt : text.length)
  } else raw = withoutComments(text)
  // As copied (#776): in quote marks of any kind, with marks that don't show at its ends, or as a mail link.
  let email: string | null = bare(raw)
  if (isMailto(email)) {
    email = mailtoAddress(email.slice(7))
    if (email === null) return null
    email = bare(email)
  }
  // A letter at a time, as the service lowercases it: a whole string's final sigma is read by context, which Java reads otherwise.
  email = [...email].map(c => c.toLowerCase()).join('')
  if (!email.includes('@') || email.startsWith('@') || email.endsWith('@') || [...email].some(c => SPACE.test(c))) return null
  return email
}

/** Addresses.valid: Java's \s is these six alone. A domain has no `?` or `#` (a link's subject or part left on it, #776). */
const EMAIL = /^[^ \t\n\v\f\r@<>(),;:"[\]\\]+@[^ \t\n\v\f\r@<>(),;:"[\]\\?#]+\.[^ \t\n\v\f\r@<>(),;:"[\]\\?#]+$/
/**
 * In an address, what doesn't show (format characters, and Unicode's other default-ignorable ones: the combining
 * grapheme joiner, Hangul fillers, Khmer inherent vowels, variation selectors), quote marks other than ASCII's, and
 * what is no letter this computer knows (#776), Addresses.HIDDEN: a code point not assigned in its Unicode, which a
 * newer Unicode may lowercase where an older one doesn't, so Compose and the service would read it as two addresses
 * (refused by whichever is older, so never sent as another), and one for private use, which each font draws its own
 * way. Control characters are the service's to name as it sends (a misread address, a character Outlook can't take).
 */
const HIDDEN =
  /[\p{Cn}\p{Co}\p{Cf}\u034f\u115f\u1160\u17b4\u17b5\u180b-\u180f\u2065\u3164\ufe00-\ufe0f\uffa0\ufff0-\ufff8\u{e0000}-\u{e0fff}\u2018-\u201f\u00ab\u00bb\u2039\u203a\u300c-\u300f\u301d-\u301f\uff02\uff07]/u
/** Addresses.written: an address as a header has it, read as written, which may hold what doesn't show. */
const written = (email: string): boolean => email.length <= 254 && EMAIL.test(email)
const valid = (email: string): boolean => written(email) && !HIDDEN.test(email)
/** Whether [email] is one whole address and no more, as written (a sender's, a Quiet rule's: Addresses.written). */
export const isAddress = written

/** The address of one entry, as Addresses.parse reads it: null for none, or one reordered as it is shown. */
const addressOf = (entry: string): string | null => {
  const email = REORDERS.test(entry) ? null : mailbox(entry)
  return email !== null && valid(email) ? email : null
}

/**
 * A field as the service reads it to send (Addresses.parse): the addresses it goes to, each once, and the entries that
 * aren't addresses, as typed, in order. The service turns the message down for the first of those.
 */
export function readField(field: string): { readonly emails: readonly string[]; readonly bad: readonly string[] } {
  const emails = new Set<string>()
  const bad: string[] = []
  // Addresses.parse first makes each ';' a ','; splitList parts at either alike, so who it goes to is the same, and
  // an entry is named as written, as its token holds it.
  for (const part of scan(field).entries) {
    const email = addressOf(part)
    if (email === null) bad.push(part)
    else emails.add(email)
  }
  return { emails: [...emails], bad }
}

/** [entries] in quotation marks, as a sentence lists them: “a”, “b” and “c”. */
export const listed = (entries: readonly string[]): string => {
  const quoted = entries.map(e => `“${e}”`)
  return quoted.length < 2 ? quoted.join('') : `${quoted.slice(0, -1).join(', ')} and ${quoted.at(-1)}`
}

/** Of HIDDEN, a letter this computer's Unicode may only be too old for, and one for private use: said, as nothing of it shows (#797). */
const UNKNOWN = /[\p{Cn}\p{Co}]/gu
/** Joiners (ZWNJ, ZWJ), which don't show: some Persian and Indic domains are written with one (#798). */
const JOINERS = /[\u200c\u200d]/g

/** The joiner in [email]'s domain, when it is all that is wrong with it and is among letters that take one: in a domain of ASCII's it was only copied along. */
function joinerIn(email: string): string | undefined {
  const at = email.lastIndexOf('@') + 1
  const domain = email.slice(at)
  const joined = domain.split('.').filter(l => l.search(JOINERS) >= 0)
  const takesOne = joined.every(l => /[^\x00-\x7f]/.test(l.replace(JOINERS, '')))
  return takesOne && valid(email.slice(0, at) + domain.replace(JOINERS, '')) ? domain.match(JOINERS)?.[0] : undefined
}

/**
 * What is wrong with [entry] when it would be an address but for a character Mail doesn't know, or one for private use
 * (#797), or for a joiner in its domain, whose xn-- form is taken (#798): said after the entry, or after “It”. Null for any other, one with something else wrong too among them. The service says the same (Addresses.whyNot).
 */
export function whyNot(entry: string): string | null {
  const email = REORDERS.test(entry) ? null : mailbox(entry)
  if (email === null || !written(email)) return null
  const joiner = joinerIn(email)
  if (joiner) return `has a character that doesn’t show (${codeOf(joiner)}) in its domain, so Mail doesn’t send to it. Type the domain in its xn-- form instead.`
  const c = valid(email.replace(UNKNOWN, 'x')) ? email.match(UNKNOWN)?.[0] : undefined
  if (c === undefined) return null
  const code = codeOf(c)
  return /\p{Co}/u.test(c)
    ? `has a private-use character (${code}), which computers show differently, so Mail doesn’t send to it. Type the address without it.`
    : `has a character this version of Mail doesn’t know (${code}), so it can’t send to it. A newer Mail may know it.`
}

/** [c] by its code point, U+200C. */
const codeOf = (c: string): string => `U+${c.codePointAt(0)!.toString(16).toUpperCase().padStart(4, '0')}`

/** What Compose says beside a field holding [bad] entries: which, and how to put it right ([one], [more]). */
export function notAddressWords(
  bad: readonly string[],
  one = 'Choose someone from the list or type a whole address.',
  more = 'Choose people from the list or type whole addresses.',
): string {
  const said = bad.map(e => ({ entry: e, why: whyNot(e) }))
  const plain = said.filter(s => s.why === null).map(s => s.entry)
  return [
    ...(plain.length === 0 ? [] : plain.length === 1 ? [`${listed(plain)} isn’t an email address. ${one}`] : [`${listed(plain)} aren’t email addresses. ${more}`]),
    ...said.filter(s => s.why !== null).map(s => `${listed([s.entry])} ${s.why}`),
  ].join(' ')
}

/**
 * Everyone To, Cc and Bcc hold together, each once, as the service sends to them (SendRequest.recipients): someone in
 * any of them is enough, as in Apple Mail (#248, #254). Empty: no one, and the message isn't sent. Read only once none
 * holds an entry that isn't an address (readField's bad), which is said first.
 */
export const recipients = (to: string, cc: string, bcc = ''): readonly string[] =>
  [...new Set([...readField(to).emails, ...readField(cc).emails, ...readField(bcc).emails])]

/**
 * What Compose says as Send is pressed with no one to send to, naming the fields shown (To and Cc always, #269; Bcc when
 * shown), and what to do about it. With Bcc shown, the service's own words (address-cases.json `noOne`).
 */
export const noOneWords = (shown: { readonly bcc: boolean }): string =>
  `Add someone to send this to, in ${shown.bcc ? 'To, Cc or Bcc' : 'To or Cc'}.`

/** An address to compare, as the service compares them (Invites.normal), which also takes a domain written with its letters and as DNS has it for one: lower case; at Gmail, dots and a +tag before the @ ignored. */
export function sameAddress(email: string): string {
  const e = email.trim().toLowerCase()
  const at = e.lastIndexOf('@')
  const local = at < 0 ? e : e.slice(0, at)
  const domain = at < 0 ? e : e.slice(at + 1)
  if (domain !== 'gmail.com' && domain !== 'googlemail.com') return e
  return `${local.split('+')[0]!.replaceAll('.', '')}@gmail.com`
}

/*
 * To, Cc and Bcc as tokens (#671): a field is still the text the service reads, and each of its entries ("Ada
 * <ada@example.org>", "bo@example.net", or "ada" that isn't an address) is one token. A draft, the Outbox and the
 * service keep the text; the field shows its entries.
 */

/**
 * The entries of [field], as readField reads them, each as written: a token each. One left open at the end (`<ada@…`,
 * `ada@… (Ada`, from a draft or a link) is closed on its token: else the text of any token after it would be read
 * inside it, and the message would go to none of them, or to them and not to it.
 */
export function entriesOf(field: string): string[] {
  const { entries, closers } = scan(field)
  return closers ? [...entries.slice(0, -1), entries.at(-1)! + scan(entries.at(-1)!).closers] : entries
}

/** The entries of text pasted or typed in a field: lines, as another mail app copies a list, part them too. None while a quote, `<` or `(` is open. */
export const enteredOf = (text: string): string[] => (open(text) ? [] : scan(text, true).entries)

/** Whether [text] is an entry still being written: a quoted name, an `<address>` or a `(comment)` not closed, whose comma is its own. */
export const open = (text: string): boolean => scan(text).closers !== ''

/** A field's text from its [entries], and [typed], the text not yet an entry, last: what a draft keeps and Send reads. */
export const fieldOf = (entries: readonly string[], typed = ''): string => [...entries, typed.trim()].filter(s => s !== '').join(', ')

/** An entry's name and address: the name before `<address>` (unquoted), or of `address (Name)`; the address as readField reads it, null for none. */
export function entryParts(entry: string): { readonly name: string | null; readonly email: string | null } {
  const email = addressOf(entry)
  const lt = lastOutsideQuotes(entry, '<')
  let name = lt >= 0 ? trim(entry.slice(0, lt)) : commentName(entry)
  if (name.length > 1 && name.startsWith('"') && name.endsWith('"')) name = name.slice(1, -1).replace(/\\(.)/g, '$1')
  name = trim(name)
  return { name: name || null, email }
}

/**
 * The name of `address (Name)`: from the first `(` after the last `)` before a closing one at the end, as
 * /\(([^)]*)\)\s*$/ finds it, but in one pass: that pattern takes a token of many `(` quadratic time, drawn at each render.
 */
function commentName(entry: string): string {
  const end = entry.trimEnd()
  if (!end.endsWith(')')) return ''
  const inner = end.slice(0, -1)
  const from = inner.indexOf('(', inner.lastIndexOf(')') + 1)
  return from < 0 ? '' : inner.slice(from + 1)
}

/** Whether [entry] is no address the service would send to. */
export const notAddress = (entry: string): boolean => readField(entry).bad.length > 0
