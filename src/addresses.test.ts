import { describe, expect, it } from 'vitest'
import cases from '../service/src/test/resources/address-cases.json'
import { entryEnd, notAddressWords, readField } from './addresses'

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
