import { describe, expect, it } from 'vitest'
import cases from '../service/src/test/resources/address-cases.json'
import { enteredOf, entriesOf, entryParts, fieldOf, noOneWords, notAddress, notAddressWords, readField, recipients } from './addresses'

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
    for (const { field } of cases.cases) expect(readField(fieldOf(entriesOf(field)))).toEqual(readField(field))
  })
  it('gives each entry’s name and address, or no address', () => {
    expect(entryParts('"Lindqvist, Ada" <Ada@Example.org>')).toEqual({ name: 'Lindqvist, Ada', email: 'ada@example.org' })
    expect(entryParts('"Ada \\"Ace\\"" <a@example.org>')).toEqual({ name: 'Ada "Ace"', email: 'a@example.org' })
    expect(entryParts('<ada@example.org>')).toEqual({ name: null, email: 'ada@example.org' })
    expect(entryParts('ada@example.org (Ada L)')).toEqual({ name: 'Ada L', email: 'ada@example.org' })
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
