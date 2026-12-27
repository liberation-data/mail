import { describe, expect, it } from 'vitest'
import cases from '../service/src/test/resources/address-cases.json'
import { enteredOf, entriesOf, entryParts, fieldOf, noOneWords, notAddress, notAddressWords, open, readField, recipients } from './addresses'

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

describe('a very long field is read at once, not in time that grows as its square (#671)', () => {
  // Each took seconds before: an '@' looked for at every ':', an address looked for among all before it, a name of many '('.
  it.each([
    ['a group’s colons after a long entry', () => readField(`${'a'.repeat(200_000)}@${':'.repeat(200_000)}`)],
    ['fifty thousand people pasted', () => readField(Array.from({ length: 50_000 }, (_, i) => `p${i}@example.org`).join(', '))],
    ['a token of many brackets', () => entryParts(entriesOf('('.repeat(100_000))[0]!)],
  ])('%s', (_, read) => {
    const from = performance.now()
    read()
    expect(performance.now() - from).toBeLessThan(1000)
  })
  it('reads the same', () => {
    expect(readField(`Team: a@example.org, ${'x'.repeat(10)}@example.org: b@example.org;`)).toEqual(readField(`Team: a@example.org, xxxxxxxxxx@example.org: b@example.org;`))
    expect(readField('"a\\@b": c@example.org').emails).toEqual([])
    expect(readField('a@example.org, b@example.org, a@example.org').emails).toEqual(['a@example.org', 'b@example.org'])
  })
})
