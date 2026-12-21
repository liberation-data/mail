import { describe, expect, it } from 'vitest'
import cases from '../service/src/test/resources/address-cases.json'
import { entryEnd, noOneWords, notAddressWords, readField, recipients } from './addresses'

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
    expect(noOneWords({ cc: true, bcc: true })).toBe(cases.noOne)
    expect(noOneWords({ cc: false, bcc: false })).toBe('Add someone to send this to, in To.')
    expect(noOneWords({ cc: true, bcc: false })).toBe('Add someone to send this to, in To or Cc.')
    expect(noOneWords({ cc: false, bcc: true })).toBe('Add someone to send this to, in To or Bcc.')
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

describe('where an entry ends, for the keyboard to go back to it', () => {
  it('is the entry itself, not the same letters inside another', () => {
    const field = 'Tess Calder <tess@harbourside.example>, te'
    expect(entryEnd(field, 'te')).toBe(field.length)
    expect(entryEnd('te, tess@example.org', 'te')).toBe(2)
    expect(entryEnd('bo@example.net;  te  , x', 'te')).toBe(19)
    expect(entryEnd('a (b)?, x', 'a (b)?')).toBe(6)
  })
  it('is the field’s end when it can’t be found as typed', () => {
    expect(entryEnd('Friends: te', 'te')).toBe(11)
  })
})
