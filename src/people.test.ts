import { describe, expect, it, vi } from 'vitest'
import { ME, THREADS } from './data'
import type { Thread } from './data'
import { addressesIn, addressText, automated, fieldShown, marked, peopleIn, suggested, suggestPeople, taking, typingAt } from './people'

const at = (text: string) => {
  const caret = text.indexOf('|')
  return typingAt(text.replace('|', ''), caret)
}

describe('what is being typed', () => {
  it('is the address at the caret, between commas and semicolons', () => {
    expect(at('ad|')).toEqual({ from: 0, to: 2, typed: 'ad' })
    expect(at('bo@example.net, ad|')).toEqual({ from: 16, to: 18, typed: 'ad' })
    expect(at('bo@example.net;ad|, cy@example.net')).toEqual({ from: 15, to: 17, typed: 'ad' })
    expect(at('"Berg, Bo" <bo@example.net>, ada l|')?.typed).toBe('ada l')
    // A comma in a comment parts nothing for the service: someone put in there would take bo's place.
    expect(at('bo@example.net (work, ad|')?.from).toBe(0)
    expect(at('bo@example.net (Bo), ad|')?.typed).toBe('ad')
  })
  it('may be in quotes, or in angle brackets after a name', () => {
    expect(at('"lind|')).toEqual({ from: 0, to: 5, typed: 'lind' })
    expect(at('"lind, a|')?.typed).toBe('lind, a')
    expect(at('Ada <ad|')).toEqual({ from: 0, to: 7, typed: 'ad' })
    expect(at('Ada <ad|>')).toBeNull()
  })
  it('is nothing in the middle of an address, after a whole one, or with no letter or digit', () => {
    for (const text of ['ad|a', '|ada', 'Ada <ada@example.org>|', '|', 'ada@example.org, |', '@|', '"|']) expect(at(text)).toBeNull()
  })
})

describe('taking someone', () => {
  const put = (text: string, name: string | null, email: string) => {
    const caret = text.indexOf('|')
    const bare = text.replace('|', '')
    const t = taking(bare, typingAt(bare, caret)!, { name, email })
    const now = bare.slice(0, t.from) + t.text + bare.slice(t.to)
    return `${now.slice(0, t.caret)}|${now.slice(t.caret)}`
  }
  it('puts them in place of what was typed, and goes on to the next', () => {
    expect(put('ad|', 'Ada Lindqvist', 'ada@example.org')).toBe('Ada Lindqvist <ada@example.org>, |')
    expect(put('bo@example.net, ad|', null, 'ada@example.org')).toBe('bo@example.net, ada@example.org, |')
    expect(put('bo@example.net,ad|', null, 'ada@example.org')).toBe('bo@example.net, ada@example.org, |')
    expect(put('ad|, bo@example.net', 'Ada', 'ada@example.org')).toBe('Ada <ada@example.org>, |bo@example.net')
    expect(put('Someone <ad|', 'Ada', 'ada@example.org')).toBe('Ada <ada@example.org>, |')
  })
  it('quotes a name that needs it, as the service reads it', () => {
    expect(addressText({ name: "Dr. Ada O'Brien-Lee", email: 'a@example.org' })).toBe("Dr. Ada O'Brien-Lee <a@example.org>")
    expect(addressText({ name: 'Lindqvist, Ada', email: 'a@example.org' })).toBe('"Lindqvist, Ada" <a@example.org>')
    expect(addressText({ name: 'Ada "Ace" <L>', email: 'a@example.org' })).toBe('"Ada \\"Ace\\" <L>" <a@example.org>')
    expect(addressText({ name: 'Zoë', email: 'z@example.org' })).toBe('"Zoë" <z@example.org>')
    expect(addressText({ name: 'Ada, "x" <L>; (=:', email: 'd@example.org' })).toBe('"Ada, \\"x\\" <L>; (=:" <d@example.org>')
    // Read back as one address, its commas its own.
    expect(addressesIn('"Lindqvist, Ada; \\"A\\"" <A@example.org>, bo@example.net')).toEqual(['a@example.org', 'bo@example.net'])
  })
  it('a field is shown without the comma after its last address', () => {
    expect(fieldShown('Ada <a@example.org>, ')).toBe('Ada <a@example.org>')
    expect(fieldShown('a@example.org, b@example.org')).toBe('a@example.org, b@example.org')
  })
  it('knows who is in the field already, but for the one being typed', () => {
    const text = 'Ada <ADA@example.org>, bo@example.net, cy@example.net'
    expect(addressesIn(text, typingAt(text, text.length)!)).toEqual(['ada@example.org', 'bo@example.net'])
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

describe('what was typed, marked', () => {
  const marks = (text: string, typed: string, address = false) => marked(text, typed, address).map(p => (p.mark ? `[${p.text}]` : p.text)).join('')
  it('at the start of a word, whatever its case and accents', () => {
    expect(marks('Zoë Ångström', 'zoe ang')).toBe('[Zoë] [Ång]ström')
    expect(marks('Zoe\u0308 B', 'zoe')).toBe('[Zoe\u0308] B')
    expect(marks('Groß', 'gros')).toBe('[Groß]')
    expect(marks('Hannah', 'an')).toBe('Hannah')
    expect(marks('👋 Ada', 'ad')).toBe('👋 [Ad]a')
    expect(marks('ada@mail.example.com', 'mail.e', true)).toBe('ada@[mail.e]xample.com')
    expect(marks('cy@example.com', 'com', true)).toBe('cy@example.com')
    expect(marks('cy@harbour.co.uk', 'co', true)).toBe('cy@harbour.co.uk')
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
    expect(peopleIn(THREADS, 'a').length).toBeLessThanOrEqual(6)
  })
})

it('addresses no one reads are told as the service tells them (MailContactsTest.kt)', () => {
  for (const a of ['no-reply@shop.example', 'alerts+noreply@shop.example', 'do_not_reply@shop.example', 'bounces+8=x@shop.example', 'mailer-daemon@example.org', 'notifications@gitforge.example', 'dev-request@example.org', 'team@lists.example.org', 'x@googlegroups.com']) expect(automated(a), a).toBe(true)
  for (const a of ['nora.reply@example.org', 'ada@example.org', 'owner@shop.example']) expect(automated(a), a).toBe(false)
})
