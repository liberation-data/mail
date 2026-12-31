import { describe, expect, it } from 'vitest'
import cases from '../service/src/test/resources/address-cases.json'
import { enteredOf, entriesOf, entryParts, fieldOf, isAddress, noOneWords, notAddress, notAddressWords, open, readField, recipients, whyNot } from './addresses'

/* The table the service's own test reads too (AddressCasesTest.kt): Compose and the service read a field alike (#235). */
describe('a To or Cc field, read as the service reads it to send', () => {
  for (const { field, emails, bad } of cases.cases) {
    it(JSON.stringify(field).slice(0, 80), () => {
      expect(readField(field)).toEqual({ emails, bad })
    })
  }

  it('holds cases of each kind: whole addresses, none, and entries that are not addresses', () => {
    expect(cases.cases.filter(c => c.bad.length === 0 && c.emails.length > 0).length).toBeGreaterThan(5)
    expect(cases.cases.filter(c => c.bad.length > 0).length).toBeGreaterThan(5)
  })
})

/* The same table's To, Cc and Bcc read together (SendRequest.recipients): someone in any is enough (#248, #254). */
describe('who a message goes to, To, Cc and Bcc together, as the service sends it', () => {
  for (const c of cases.recipients) {
    const bcc = (c as { bcc?: string }).bcc ?? ''
    it(JSON.stringify({ to: c.to, cc: c.cc, bcc }), () => {
      expect(recipients(c.to, c.cc, bcc)).toEqual(c.emails)
    })
  }

  it('holds cases of each kind: To alone, Cc alone, Bcc alone, all three, and no one', () => {
    const r = cases.recipients.map(c => ({ ...c, bcc: (c as { bcc?: string }).bcc ?? '' }))
    const has = (field: string) => readField(field).emails.length > 0
    expect(r.some(c => c.emails.length && !has(c.to) && !has(c.bcc))).toBe(true)
    expect(r.some(c => c.emails.length && !has(c.cc) && !has(c.bcc))).toBe(true)
    expect(r.some(c => c.emails.length && !has(c.to) && !has(c.cc))).toBe(true)
    expect(r.some(c => has(c.to) && has(c.cc) && has(c.bcc))).toBe(true)
    expect(r.filter(c => !c.emails.length).length).toBeGreaterThan(2)
  })

  it('with no one, says what the service says, and what to do: where to add someone, in the fields shown', () => {
    expect(noOneWords({ bcc: true })).toBe(cases.noOne)
    expect(noOneWords({ bcc: false })).toBe('Add someone to send this to, in To or Cc.')
  })
})

describe('what Compose says of an entry that is not an address', () => {
  it('names it, and how to put it right', () => {
    expect(notAddressWords(['te'])).toBe('“te” isn’t an email address. Choose someone from the list or type a whole address.')
  })
  it('names each, when there are more', () => {
    expect(notAddressWords(['te', 'Bo Smith'])).toBe('“te” and “Bo Smith” aren’t email addresses. Choose people from the list or type whole addresses.')
    expect(notAddressWords(['a', 'b', 'c'])).toBe('“a”, “b” and “c” aren’t email addresses. Choose people from the list or type whole addresses.')
  })
  it('says why, by the table the service reads too, when only a character Mail does not know or a private-use one is wrong (#797)', () => {
    expect(cases.strange.length).toBeGreaterThan(3)
    for (const { entry, why } of cases.strange) {
      expect([entry, notAddress(entry), whyNot(entry)]).toEqual([entry, true, why])
      expect(notAddressWords([entry])).toBe(`“${entry}” ${why}`)
    }
    // The last is 255 long, one too many, though 254 with a plain letter for its astral character.
    for (const entry of ['ada', 'ad\u200ba@example.org', 'ada\u{e000}', 'a\u200bd\u{e000}a@example.org', 'Ada \u2067 <a\u{e000}da@example.org>', `${'a'.repeat(241)}\u{10fffd}@example.org`,
      // A joiner in a domain of plain letters, before the @, or beside something else that is wrong (#798).
      'ada@exam\u200cple.org', 'ad\u200da@example.org', 'a\u200bda@\u0646\u0627\u0645\u0647\u200c\u0627\u06cc.example', 'ada@exam\u200cple.\u0646\u0627\u0645\u0647\u200c\u0627\u06cc.example']) expect([entry, notAddress(entry), whyNot(entry)]).toEqual([entry, true, null])
  })
  it('says the usual of the others beside it', () => {
    const { entry, why } = cases.strange[0]!
    expect(notAddressWords(['te', entry, 'bo'])).toBe(`“te” and “bo” aren’t email addresses. Choose people from the list or type whole addresses. “${entry}” ${why}`)
  })
})

describe('a field as tokens (#671)', () => {
  it('has an entry for each address, as readField reads them: quoted commas, groups and lines kept apart', () => {
    expect(entriesOf('"Lindqvist, Ada" <ada@example.org>; bo@example.net,, ')).toEqual(['"Lindqvist, Ada" <ada@example.org>', 'bo@example.net'])
    expect(entriesOf('"Lindqvist; Ada" <ada@example.org>')).toEqual(['"Lindqvist; Ada" <ada@example.org>'])
    // Being typed: nothing yet while a quote or bracket is open.
    expect(enteredOf('"Reed, Pri')).toEqual([])
    expect(enteredOf('Priya <priya@exam')).toEqual([])
    // Pasted: a line each, too.
    expect(enteredOf('Ada <ada@example.org>\nbo@example.net\r\ncy')).toEqual(['Ada <ada@example.org>', 'bo@example.net', 'cy'])
    expect(entriesOf('Friends: ada@example.org, bo@example.net;')).toEqual(['ada@example.org', 'bo@example.net'])
    expect(entriesOf(' , ')).toEqual([])
  })
  it('is its entries again, then the text still typed: what a draft keeps', () => {
    expect(fieldOf(['Ada <ada@example.org>', 'bo@example.net'], ' cy@ex ')).toBe('Ada <ada@example.org>, bo@example.net, cy@ex')
    expect(fieldOf([], '  ')).toBe('')
    for (const { field } of cases.cases.filter(c => !open(c.field))) expect(readField(fieldOf(entriesOf(field)))).toEqual(readField(field))
  })
  it('gives each entry’s name and address, or no address', () => {
    expect(entryParts('"Lindqvist, Ada" <Ada@Example.org>')).toEqual({ name: 'Lindqvist, Ada', email: 'ada@example.org' })
    expect(entryParts('"Ada \\"Ace\\"" <a@example.org>')).toEqual({ name: 'Ada "Ace"', email: 'a@example.org' })
    expect(entryParts('<ada@example.org>')).toEqual({ name: null, email: 'ada@example.org' })
    expect(entryParts('ada@example.org (Ada L)')).toEqual({ name: 'Ada L', email: 'ada@example.org' })
    expect(entryParts('ada@example.org (work) (Ada L) ')).toEqual({ name: 'Ada L', email: 'ada@example.org' })
    expect(entryParts('ada@example.org ((Ada L)')).toEqual({ name: '(Ada L', email: 'ada@example.org' })
    expect(entryParts('ada')).toEqual({ name: null, email: null })
    expect(entryParts('tess@harbourside')).toEqual({ name: null, email: null })
    expect([notAddress('ada'), notAddress('Ada <ada@example.org>')]).toEqual([true, false])
  })
})

describe('an address pasted as it was copied (#776)', () => {
  it('is a token that is the address: quote marks, marks that don’t show and a mail link’s scheme and query aside', () => {
    expect(entryParts('“Ada@Example.org”')).toEqual({ name: null, email: 'ada@example.org' })
    expect(entryParts('\u200b«ada@example.org»\u200f')).toEqual({ name: null, email: 'ada@example.org' })
    expect(entryParts('Ada Lindqvist <mailto:ada%40example.org?subject=Hi>')).toEqual({ name: 'Ada Lindqvist', email: 'ada@example.org' })
    // The token keeps the link as pasted: its scheme is no group's name, so its query is read as a link's.
    expect(enteredOf('mailto:ada@example.org?subject=Hi')).toEqual(['mailto:ada@example.org?subject=Hi'])
    expect(entryParts('mailto:ada@example.org?subject=Hi')).toEqual({ name: null, email: 'ada@example.org' })
  })
  it('adds no one a link’s query names: they are not in the field’s tokens, so not sent to', () => {
    const field = 'mailto:ada@example.org?cc=eve@example.net&bcc=mallory@example.net'
    expect(enteredOf(field)).toEqual([field])
    expect(recipients(field, '', 'mailto:bo@example.net?bcc=eve@example.net')).toEqual(['ada@example.org', 'bo@example.net'])
    // A comma in the query parts the field there, as it does anywhere: the address after it is a token of its own, shown.
    expect(enteredOf('mailto:ada@example.org?cc=eve@example.net,bo@example.net')).toEqual(['mailto:ada@example.org?cc=eve@example.net', 'bo@example.net'])
  })
  it('is read in time however long a paste is: a link’s scheme is looked for once an entry, not at each colon after it', () => {
    const t = performance.now()
    expect(readField(`${'\u200b'.repeat(20_000)}mailto:${':'.repeat(20_000)}`).emails).toEqual([])
    expect(performance.now() - t).toBeLessThan(1000)
  })
  it('is no address when what is inside it doesn’t show or reorders it as shown, or a line break is escaped in it', () => {
    for (const entry of ['ad\u200ba@example.org', 'ada@\u202egro.elpmaxe', 'Ada \u2067 <ada@example.org>', 'o’brien@example.org', 'mailto:ada@example.org%0D%0ABcc:eve@example.net']) {
      expect([entry, notAddress(entry), entryParts(entry).email]).toEqual([entry, true, null])
    }
  })
})

describe('a sender’s address, as a Quiet rule has it (Addresses.written)', () => {
  it('is read as written: a mark inside it that doesn’t show doesn’t make it none, as it does a pasted one (#776)', () => {
    for (const from of ['ad\u200ba@example.org', 'o’brien@example.org']) expect([from, isAddress(from), notAddress(from)]).toEqual([from, true, true])
    for (const from of ['ada@example.org?x', 'ada', 'ada@example.org>']) expect([from, isAddress(from)]).toEqual([from, false])
  })
})

describe('each mark copied around an address, by the table the service reads too (#776)', () => {
  const hex = (c: string) => `U+${c.codePointAt(0)!.toString(16).padStart(4, '0')}`
  it('is taken off its ends; one that doesn’t show inside it makes it none', () => {
    expect(cases.unseen.length > 10 && cases.quotes.length > 10).toBe(true)
    for (const c of cases.unseen + cases.quotes) {
      expect([hex(c), readField(`${c}ada@example.org${c}`).emails]).toEqual([hex(c), ['ada@example.org']])
      expect([hex(c), readField(`Ada <${c}ada@example.org${c}>`).emails]).toEqual([hex(c), ['ada@example.org']])
    }
    for (const c of cases.unseen) expect([hex(c), notAddress(`ad${c}a@example.org`)]).toEqual([hex(c), true])
  })
})

describe('a field’s tokens, read together as the service reads the field (#671)', () => {
  it('a bracket left open is no token yet: its comma is its own, so it never swallows the next token', () => {
    expect(enteredOf('ada@example.org (Ada')).toEqual([])
    expect(enteredOf('ada@example.org (Ada, Lindqvist)')).toEqual(['ada@example.org (Ada, Lindqvist)'])
    // As the service reads it: a token with an open bracket would take every one after it in, unsent.
    expect(readField('ada@example.org (Ada, bo@example.net (Bo)').emails).toEqual(['ada@example.org'])
  })
})

/*
 * One scanner reads a field (#671): the tokens it shows, what Compose and the service read it to send, and whether text
 * typed is still open. Each row's emails and bad are in address-cases.json too, so the service's test holds it to them.
 */
describe('a field’s tokens are who it goes to, on tricky text (#671)', () => {
  const rows: readonly { readonly field: string; readonly tokens: readonly string[] }[] = [
    { field: '"Lindqvist, Ada" <ada@example.org>; "Reed; Priya" <priya@example.net>', tokens: ['"Lindqvist, Ada" <ada@example.org>', '"Reed; Priya" <priya@example.net>'] },
    { field: '"Ada \\"Ace\\", L" <ada@example.org>, bo@example.net', tokens: ['"Ada \\"Ace\\", L" <ada@example.org>', 'bo@example.net'] },
    // An escaped backslash closes the quote for the scanner; mailbox (as Headers.mailbox) reads it as open: not an address, so it stops Send.
    { field: '"Ada \\\\" <ada@example.org>, bo@example.net', tokens: ['"Ada \\\\" <ada@example.org>', 'bo@example.net'] },
    { field: 'ada@example.org (Ada (Lindqvist)), bo@example.net', tokens: ['ada@example.org (Ada (Lindqvist))', 'bo@example.net'] },
    { field: '<ada,x@example.org>, bo@example.net', tokens: ['<ada,x@example.org>', 'bo@example.net'] },
    { field: 'ada@evil.example <bo@example.net>', tokens: ['ada@evil.example <bo@example.net>'] },
    { field: 'Ada <Lindqvist> <ada@example.org>', tokens: ['Ada <Lindqvist> <ada@example.org>'] },
    { field: 'Team: a@example.org, b@example.org; c@example.org', tokens: ['a@example.org', 'b@example.org', 'c@example.org'] },
    { field: '"Team: A" <a@example.org>', tokens: ['"Team: A" <a@example.org>'] },
    { field: 'Tëss <tess+news@bücher.example>, ada+x@example.org', tokens: ['Tëss <tess+news@bücher.example>', 'ada+x@example.org'] },
    { field: 'ada@example.org,; ,', tokens: ['ada@example.org'] },
    { field: ' \t ada@example.org \n, bo@example.net ', tokens: ['ada@example.org', 'bo@example.net'] },
    // A line break parts entries only as pasted (enteredOf): the service reads it as one, not an address.
    { field: 'ada@example.org\nbo@example.net', tokens: ['ada@example.org\nbo@example.net'] },
    { field: 'Team:;', tokens: [] },
  ]
  const shared = (field: string) => cases.cases.find(c => c.field === field)
  for (const { field, tokens } of rows) {
    it(JSON.stringify(field), () => {
      // Read by the service's rule, as the service's own test reads the same row.
      expect(shared(field), 'in address-cases.json').toBeDefined()
      expect(readField(field)).toEqual({ emails: shared(field)!.emails, bad: shared(field)!.bad })
      // The tokens shown, each its own entry, none open.
      expect(entriesOf(field)).toEqual(tokens)
      for (const t of tokens) {
        expect(entriesOf(t)).toEqual([t])
        expect(open(t)).toBe(false)
      }
      // Its tokens put back together are read as the field was, and each token is read as it is alone.
      const joined = fieldOf(tokens)
      expect(readField(joined)).toEqual(readField(field))
      expect(entriesOf(joined)).toEqual(tokens)
      expect([...new Set(tokens.flatMap(t => readField(t).emails))]).toEqual(readField(field).emails)
      expect(tokens.filter(notAddress)).toEqual(readField(field).bad)
      // Typed or pasted, the same tokens, but a line break parts them too.
      if (!field.includes('\n')) expect(enteredOf(field)).toEqual(tokens)
    })
  }
  it('names an entry that is not an address as its token holds it, `;` in its quotes and all, for the keyboard to go to it', () => {
    const field = 'bo@example.net, "Reed; Priya" <priya@exam>'
    expect(readField(field).bad).toEqual(['"Reed; Priya" <priya@exam>'])
    expect(entriesOf(field)).toContain(readField(field).bad[0])
  })
  it('a line pasted parts entries too, outside quotes and brackets', () => {
    expect(enteredOf('ada@example.org\nbo@example.net')).toEqual(['ada@example.org', 'bo@example.net'])
    expect(enteredOf('"Ada\nL" <ada@example.org>')).toEqual(['"Ada\nL" <ada@example.org>'])
  })

  it('one left open at the end, as a draft or a link may hold it, is closed on its token, and never takes in one after it', () => {
    for (const [field, token] of [
      ['<ada@example.org', '<ada@example.org>'],
      ['ada@example.org (Ada', 'ada@example.org (Ada)'],
      ['"Calder, Tess', '"Calder, Tess"'],
      ['"Ada \\', '"Ada \\\\"'],
      ['<"Ada (x', '<"Ada (x">'],
      ['<a (b', '<a (b)>'],
      ['bo@example.net, ada@example.org (Ada, cy@example.net (Cy)', 'ada@example.org (Ada, cy@example.net (Cy))'],
    ] as const) {
      expect(open(field)).toBe(true)
      expect(enteredOf(field)).toEqual([])
      const tokens = entriesOf(field)
      expect(tokens.at(-1)).toBe(token)
      expect(open(token)).toBe(false)
      const more = [...tokens, 'Dee <dee@example.org>']
      expect(entriesOf(fieldOf(more))).toEqual(more)
      expect(readField(fieldOf(more)).emails).toEqual([...new Set(more.flatMap(t => readField(t).emails))])
      expect(readField(fieldOf(more)).emails).toContain('dee@example.org')
    }
  })
})

// How long a very long field takes to read: addressSpeed.test.ts, for every function that reads one.
describe('a field read by the faster code reads the same (#671)', () => {
  it('groups, escaped @ and repeats', () => {
    expect(readField(`Team: a@example.org, ${'x'.repeat(10)}@example.org: b@example.org;`)).toEqual(readField(`Team: a@example.org, xxxxxxxxxx@example.org: b@example.org;`))
    expect(readField('"a\\@b": c@example.org').emails).toEqual([])
    expect(readField('a@example.org, b@example.org, a@example.org').emails).toEqual(['a@example.org', 'b@example.org'])
  })
})

/*
 * The code as it was before reading was made linear (#671 review pass 3), kept only here: the fast code must read every
 * field exactly as it did, on many made-up fields of the characters that steer it.
 */
describe('a field is read as the slower code read it (#671)', () => {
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
  function scan(value: string, lines = false) {
    const out: string[] = []
    let cur = ''
    let quoted = false
    let escaped = false
    let angle = 0
    let comment = 0
    for (let i = 0; i < value.length; i++) {
      const c = value[i]!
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
      else if (c === ':' && !cur.includes('@')) cur = ''
      else if (c === ',' || c === ';' || (lines && (c === '\n' || c === '\r'))) {
        out.push(cur)
        cur = ''
      } else cur += c
    }
    out.push(cur)
    const closers = (quoted ? (escaped ? '\\"' : '"') : '') + ')'.repeat(comment) + '>'.repeat(angle)
    return { entries: out.map(trim).filter(s => s !== ''), closers }
  }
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
  const EMAIL = /^[^ \t\n\v\f\r@<>(),;:"[\]\\]+@[^ \t\n\v\f\r@<>(),;:"[\]\\]+\.[^ \t\n\v\f\r@<>(),;:"[\]\\]+$/
  const valid = (email: string): boolean => email.length <= 254 && EMAIL.test(email)
  function oldReadField(field: string) {
    const emails: string[] = []
    const bad: string[] = []
    for (const part of scan(field).entries) {
      const email = mailbox(part)
      if (email === null || !valid(email)) bad.push(part)
      else if (!emails.includes(email)) emails.push(email)
    }
    return { emails, bad }
  }
  function oldName(entry: string): string | null {
    const lt = lastOutsideQuotes(entry, '<')
    let name = lt >= 0 ? trim(entry.slice(0, lt)) : (/\(([^)]*)\)\s*$/.exec(entry)?.[1] ?? '')
    if (name.length > 1 && name.startsWith('"') && name.endsWith('"')) name = name.slice(1, -1).replace(/\\(.)/g, '$1')
    name = trim(name)
    return name || null
  }
  const oldEntriesOf = (field: string): string[] => {
    const { entries, closers } = scan(field)
    return closers ? [...entries.slice(0, -1), entries.at(-1)! + scan(entries.at(-1)!).closers] : entries
  }

  // A small seeded generator, so a failure names a field that fails again.
  let seed = 671
  const next = () => (seed = (seed * 1103515245 + 12345) % 2 ** 31) / 2 ** 31
  const made = (pieces: string | readonly string[], n: number) =>
    Array.from({ length: n }, () => Array.from({ length: 1 + Math.floor(next() * 14) }, () => pieces[Math.floor(next() * pieces.length)]).join(''))

  it('a name of `address (Name)`, on every shape of brackets, quotes and spaces', () => {
    for (const entry of [...made('()"<>@ a', 20_000), ...made(['(', ')', ' ', 'a@b.c', '((', '))', '"'], 10_000), ...made('()@ a.\t\n\u00a0', 5000)]) {
      expect([entry, entryParts(entry).name]).toEqual([entry, oldName(entry)])
    }
  })

  it('a field’s tokens, entries, openness and who it goes to, on every shape of quotes, escapes, brackets, groups and lines', () => {
    const fields = [...made('"\\<>()@:;, a\n', 30_000), ...made('a@b.c:;,"\\( )<>\r', 10_000).map(s => s + ' x@y.z'),
      ...made(['"', '\\', '\\@', '\\"', ':', '@', 'a@b.c', ',', ';', '(', ')', '<', '>', ' '], 30_000)]
    for (const field of fields) {
      expect([field, entriesOf(field), enteredOf(field), open(field), readField(field)]).toEqual([
        field,
        oldEntriesOf(field),
        scan(field).closers ? [] : scan(field, true).entries,
        scan(field).closers !== '',
        oldReadField(field),
      ])
    }
  })
})
