import { describe, expect, it, vi } from 'vitest'
import { ME, THREADS } from './data'
import type { Thread } from './data'
import { addressText, automated, fieldShown, peopleIn, suggested, suggestPeople } from './people'
import { entriesOf } from './addresses'

describe('someone taken', () => {
  it('quotes a name that needs it, as the service reads it', () => {
    expect(addressText({ name: "Dr. Ada O'Brien-Lee", email: 'a@example.org' })).toBe("Dr. Ada O'Brien-Lee <a@example.org>")
    expect(addressText({ name: 'Lindqvist, Ada', email: 'a@example.org' })).toBe('"Lindqvist, Ada" <a@example.org>')
    expect(addressText({ name: 'Ada "Ace" <L>', email: 'a@example.org' })).toBe('"Ada \\"Ace\\" <L>" <a@example.org>')
    expect(addressText({ name: 'Zoë', email: 'z@example.org' })).toBe('"Zoë" <z@example.org>')
    expect(addressText({ name: 'Ada, "x" <L>; (=:', email: 'd@example.org' })).toBe('"Ada, \\"x\\" <L>; (=:" <d@example.org>')
    // Read back as one entry, its commas its own (#671).
    expect(entriesOf('"Lindqvist, Ada; \\"A\\"" <A@example.org>, bo@example.net')).toEqual(['"Lindqvist, Ada; \\"A\\"" <A@example.org>', 'bo@example.net'])
  })
  it('a field is shown without the comma after its last address', () => {
    expect(fieldShown('Ada <a@example.org>, ')).toBe('Ada <a@example.org>')
    expect(fieldShown('a@example.org, b@example.org')).toBe('a@example.org, b@example.org')
  })
})

describe('someone’s name', () => {
  it('is left out when it is an address or names another domain, or turns text around', () => {
    expect(suggested('Ada Lindqvist', 'ada@example.org').name).toBe('Ada Lindqvist')
    expect(suggested('support@harbourbank.example', 'x@elsewhere.example').name).toBeNull()
    expect(suggested('Harbour Bank (help@harbourbank.example)', 'x@elsewhere.example').name).toBeNull()
    expect(suggested('harbourbank.example', 'x@elsewhere.example').name).toBeNull()
    expect(suggested('ADA@example.org', 'ada@example.org').name).toBeNull()
    expect(suggested('Ada\u202E\n  L\\', 'ada@example.org').name).toBe('Ada L')
    expect(suggested('  ', 'ada@example.org').name).toBeNull()
    // Nothing of it shows.
    for (const blank of ['\u200B\u2060', '\u3164', '\u00AD \u2800']) expect(suggested(blank, 'ada@example.org').name, escape(blank)).toBeNull()
  })
  it('is left out when mail with that name came from another domain', async () => {
    const people = [{ name: 'Tess', email: 'tess@harbourside.example' }, { name: 'Harbourside', email: 'x@elsewhere.example' }]
    const fetcher = (async () => Response.json({ people })) as unknown as typeof fetch
    vi.resetModules()
    vi.doMock('./source', () => ({ SOURCE: 'service' }))
    const { suggestPeople } = await import('./people')
    expect(await suggestPeople('harb', [], undefined, fetcher)).toEqual([people[0], { name: null, email: 'x@elsewhere.example', unshown: 'Harbourside' }])
    vi.doUnmock('./source')
  })
  it('is the person’s own for someone in their address book, whatever it names but another address', async () => {
    const people = [
      { name: 'Tess', email: 'tess@harbourside.example' },
      { name: 'Harbourside', email: 'x@elsewhere.example', saved: true, foundBy: null },
      { name: 'harbourside.example help', email: 'y@elsewhere.example', saved: true },
      { name: 'tess@harbourside.example', email: 'z@elsewhere.example', saved: true },
      { name: 'Mum', email: 'anna@example.org', saved: true, foundBy: 'Harbour Choir', foundBySaved: true },
      { name: 'Dad', email: 'bo@example.org', saved: true, foundBy: 'tess@harbourside.example', foundBySaved: true },
      { name: 'Aunt', email: 'cy@example.org', saved: true, foundBy: 'Harbourside', foundBySaved: true },
      { name: 'Uncle', email: 'di@example.org', saved: true, foundBy: 'Harbourside', foundBySaved: false },
    ]
    const fetcher = (async () => Response.json({ people })) as unknown as typeof fetch
    vi.resetModules()
    vi.doMock('./source', () => ({ SOURCE: 'service' }))
    const { isTyped, suggestPeople } = await import('./people')
    const found = await suggestPeople('harb', [], undefined, fetcher)
    expect(found.map(p => p.name)).toEqual(['Tess', 'Harbourside', 'harbourside.example help', null, 'Mum', 'Dad', 'Aunt', 'Uncle'])
    // What they were found by is said, but for another's address, and another's name that only their mail gave them.
    expect(found.map(p => p.foundBy)).toEqual([undefined, undefined, undefined, undefined, 'Harbour Choir', undefined, 'Harbourside', undefined])
    // Found by another of their names, and still there as more of either is typed.
    const mum = found[4]!
    expect(['harbour ch', 'mum', 'choir anna@'].map(t => isTyped(mum, t))).toEqual([true, true, true])
    expect(isTyped(mum, 'harbourx')).toBe(false)
    vi.doUnmock('./source')
  })
})

describe('the made-up mailbox’s people', () => {
  const now = Date.parse('2026-12-15T09:00:00Z')
  const t = (from: string, to: string[], days: number, quiet?: 'newsletter'): Thread =>
    ({ id: `${from}${to}${days}`, subject: '', mailbox: 'inbox', unread: false, flagged: false, quiet, messages: [{ id: 'm', from, to, at: new Date(now - days * 86_400_000).toISOString(), body: '' }] })
  const emails = (threads: Thread[], typed: string, not: string[] = []) => peopleIn(threads, typed, not, now).map(p => p.email)

  it('those written to first, then often and lately; not the quiet, machines, or who is there already', () => {
    const threads = [
      t('marco', [ME], 0), t('marco', [ME], 0), t(ME, ['priya', 'tess'], 100), t(ME, ['priya'], 1), t('kai', [ME], 300),
      t('openrail', [ME], 1, 'newsletter'), t('gitforge', [ME], 1),
    ]
    expect(emails(threads, 'p')).toEqual(['priya@northwind.example'])
    expect(emails([...threads, t('ruth', [ME], 1)], 'r')).toEqual(['priya@northwind.example', 'ruth@example.com'])
    expect(emails(threads, 'harbourside')).toEqual(['tess@harbourside.example'])
    expect(emails(threads, 'news')).toEqual([])
    expect(emails(threads, 'gitforge')).toEqual([])
    expect(emails([...threads, t(ME, ['gitforge'], 1)], 'gitforge')).toEqual(['noreply@gitforge.example'])
    expect(emails(threads, 'p', ['priya@northwind.example'])).toEqual([])
  })
  it('you, only when no one else matches', () => {
    expect(emails([], 'alex')).toEqual(['alex@example.com'])
    expect(emails([], 'alex', ['alex@example.com'])).toEqual([])
  })
  it('the demo suggests its own', async () => {
    expect((await suggestPeople('te', []))[0]).toEqual({ name: 'Tess Calder', email: 'tess@harbourside.example' })
    expect(peopleIn(THREADS, 'a').length).toBeGreaterThan(0)
    // Nor anyone only Junk has mail from (#850).
    const junk = { ...THREADS.find(t => t.mailbox === 'spam')!, messages: [{ ...THREADS.find(t => t.mailbox === 'spam')!.messages[0]!, from: 'kai' }] }
    expect(peopleIn([{ ...junk, mailbox: 'inbox' }], 'kai').map(p => p.email)).toEqual(['kai@trailclub.example'])
    expect(peopleIn([junk], 'kai')).toEqual([])
    expect(peopleIn(THREADS, 'a').length).toBeLessThanOrEqual(6)
  })
})

it('addresses no one reads are told as the service tells them (MailContactsTest.kt)', () => {
  for (const a of ['no-reply@shop.example', 'alerts+noreply@shop.example', 'do_not_reply@shop.example', 'bounces+8=x@shop.example', 'mailer-daemon@example.org', 'notifications@gitforge.example', 'dev-request@example.org', 'team@lists.example.org', 'x@googlegroups.com']) expect(automated(a), a).toBe(true)
  for (const a of ['nora.reply@example.org', 'ada@example.org', 'owner@shop.example']) expect(automated(a), a).toBe(false)
})
