/*
 * The rule a To, Cc or Bcc field is read by before a message goes (#235): the Mail service's own, mirrored here so Compose
 * can say which entry isn't an address before its window closes. The service's check (Addresses.parse, Outgoing.kt,
 * with Headers.splitList and Headers.mailbox) stays the last word; this one only says it sooner. The two are held
 * together by one table of cases, service/src/test/resources/address-cases.json, that both tests read
 * (addresses.test.ts, AddressCasesTest.kt): a change to either rule that the table doesn't follow fails one of them.
 */

/** Kotlin's Char.isWhitespace, which the service trims by: JavaScript's \s has U+FEFF and lacks U+001C to U+001F. */
const SPACE = /[\t\n\v\f\r\x1c-\x1f\p{Zs}\u2028\u2029]/u
const trim = (s: string): string => {
  let from = 0
  let to = s.length
  while (from < to && SPACE.test(s[from]!)) from++
  while (to > from && SPACE.test(s[to - 1]!)) to--
  return s.slice(from, to)
}
const trimChars = (s: string, chars: string): string => {
  let from = 0
  let to = s.length
  while (from < to && chars.includes(s[from]!)) from++
  while (to > from && chars.includes(s[to - 1]!)) to--
  return s.slice(from, to)
}

/** Headers.splitList: split at top-level commas (and a group's `:` and `;`), outside quotes, angle brackets and comments. */
function splitList(value: string): string[] {
  const out: string[] = []
  let cur = ''
  let quoted = false
  let angle = 0
  let comment = 0
  for (let i = 0; i < value.length; i++) {
    const c = value[i]!
    if (quoted && c === '\\' && i + 1 < value.length) cur += c + value[++i]!
    else if (c === '"' && comment === 0) {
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
    else if (c === ':' && !cur.includes('@')) cur = ''
    else if (c === ',' || c === ';') {
      out.push(cur)
      cur = ''
    } else cur += c
  }
  out.push(cur)
  return out.map(trim).filter(s => s !== '')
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

/** Headers.mailbox's address: of `Name <addr>`, `<addr>`, `addr` or `addr (Name)`, lowercased; null for none. */
function mailbox(text: string): string | null {
  const lt = lastOutsideQuotes(text, '<')
  let raw: string
  if (lt >= 0) {
    const gt = text.indexOf('>', lt)
    raw = text.slice(lt + 1, gt > lt ? gt : text.length)
  } else raw = text.replace(/\([^)]*\)/g, '')
  let email = trim(raw)
  if (email.startsWith('mailto:')) email = email.slice(7)
  email = trimChars(trim(email), '\'"').toLowerCase()
  if (!email.includes('@') || email.startsWith('@') || email.endsWith('@') || [...email].some(c => SPACE.test(c))) return null
  return email
}

/** Addresses.valid: Java's \s is these six alone. */
const EMAIL = /^[^ \t\n\v\f\r@<>(),;:"[\]\\]+@[^ \t\n\v\f\r@<>(),;:"[\]\\]+\.[^ \t\n\v\f\r@<>(),;:"[\]\\]+$/
const valid = (email: string): boolean => email.length <= 254 && EMAIL.test(email)

/**
 * A field as the service reads it to send (Addresses.parse): the addresses it goes to, each once, and the entries that
 * aren't addresses, as typed, in order. The service turns the message down for the first of those.
 */
export function readField(field: string): { readonly emails: readonly string[]; readonly bad: readonly string[] } {
  const emails: string[] = []
  const bad: string[] = []
  for (const part of splitList(field.replaceAll(';', ',')).map(trim).filter(s => s !== '')) {
    const email = mailbox(part)
    if (email === null || !valid(email)) bad.push(part)
    else if (!emails.includes(email)) emails.push(email)
  }
  return { emails, bad }
}

/** [entries] in quotation marks, as a sentence lists them: “a”, “b” and “c”. */
export const listed = (entries: readonly string[]): string => {
  const quoted = entries.map(e => `“${e}”`)
  return quoted.length < 2 ? quoted.join('') : `${quoted.slice(0, -1).join(', ')} and ${quoted.at(-1)}`
}

/** What Compose says beside a field holding [bad] entries: which, and how to put it right. */
export const notAddressWords = (bad: readonly string[]): string =>
  bad.length === 1
    ? `${listed(bad)} isn’t an email address. Choose someone from the list or type a whole address.`
    : `${listed(bad)} aren’t email addresses. Choose people from the list or type whole addresses.`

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

/** The entries of [field], as readField reads them, each as written: a token each. */
export const entriesOf = (field: string): string[] => splitList(field).map(trim).filter(s => s !== '')

/** The entries of text pasted or typed in a field: lines, as another mail app copies a list, part them too. None while a quote, `<` or `(` is open. */
export const enteredOf = (text: string): string[] => (open(text) ? [] : entriesOf(text.replace(/\r?\n/g, ',')))

/**
 * Whether [text] is an entry still being written: a quoted name, an `<address>` or a `(comment)` not closed, whose comma
 * is its own. As splitList reads them: a token with one left open would take every token after it into one entry, and
 * the service would send to none of those.
 */
export function open(text: string): boolean {
  let quoted = false
  let angle = 0
  let comment = 0
  for (let i = 0; i < text.length; i++) {
    const c = text[i]
    if (quoted && c === '\\') i++
    else if (c === '"' && comment === 0) quoted = !quoted
    else if (quoted) continue
    else if (c === '(') comment++
    else if (c === ')' && comment > 0) comment--
    else if (comment > 0) continue
    else if (c === '<') angle++
    else if (c === '>' && angle > 0) angle--
  }
  return quoted || angle > 0 || comment > 0
}

/** A field's text from its [entries], and [typed], the text not yet an entry, last: what a draft keeps and Send reads. */
export const fieldOf = (entries: readonly string[], typed = ''): string => [...entries, typed.trim()].filter(s => s !== '').join(', ')

/** An entry's name and address: the name before `<address>` (unquoted), or of `address (Name)`; the address as readField reads it, null for none. */
export function entryParts(entry: string): { readonly name: string | null; readonly email: string | null } {
  const email = mailbox(entry)
  const lt = lastOutsideQuotes(entry, '<')
  let name = lt >= 0 ? trim(entry.slice(0, lt)) : (/\(([^)]*)\)\s*$/.exec(entry)?.[1] ?? '')
  if (name.length > 1 && name.startsWith('"') && name.endsWith('"')) name = name.slice(1, -1).replace(/\\(.)/g, '$1')
  name = trim(name)
  return { name: name || null, email: email !== null && valid(email) ? email : null }
}

/** Whether [entry] is no address the service would send to. */
export const notAddress = (entry: string): boolean => readField(entry).bad.length > 0
