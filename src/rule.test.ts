import { readFileSync } from 'node:fs'
import { describe, expect, it } from 'vitest'
import { asksFor, PARTS, rewritten } from './rule'
import { chips, reading, understand } from './search'
import type { Filters, Part } from './search'

describe('a search’s parts, changed one at a time (#766)', () => {
  const without = (query: string, part: Part) => rewritten(query, { part })
  const kind = (query: string, has: 'photo' | 'pdf' | 'attachment', phrase: string) => rewritten(query, { part: 'has', phrases: [phrase], is: f => f.has === has })
  const when = (query: string, phrase: string) => {
    const want = understand(phrase).since!
    return rewritten(query, { part: 'since', phrases: [phrase], is: f => f.since?.label === want.label && f.since.at.getTime() === want.at.getTime() })
  }

  it.each<[string, Part, string]>([
    ['receipts from this year', 'since', 'receipts'],
    ['from tess this week', 'since', 'from tess'],
    ['from tess this week', 'from', 'this week'],
    ['unread photos from tess', 'has', 'unread from tess'],
    ['unread photos from tess', 'unread', 'photos from tess'],
    ['Flagged Invoices From Tess', 'flagged', 'Invoices From Tess'],
    ['what did tess send last month', 'from', 'last month'],
    ['photos of dogs at the beach from tess', 'topic', 'photos from tess'],
    ['photos of dogs', 'has', 'dogs'],
    ['photos from tess this week about dogs', 'since', 'photos from tess about dogs'],
    ['mail sent on sunday from tess', 'since', 'mail sent from tess'],
    ['photos', 'has', ''],
    ['invoice for November', 'since', 'invoice'],
    ['photos from me', 'from', 'photos'],
    ['from me last week', 'from', 'last week'],
    ['emails from tess with attachments', 'from', 'emails with attachments'],
    ['mail that came yesterday', 'since', 'mail'],
    ['all mail from tess and unread', 'unread', 'all mail from tess'],
    ['unread and flagged from tess', 'unread', 'flagged from tess'],
    ['photos from Tess, this week', 'since', 'photos from Tess'],
    // The surname stays: without it, it may be someone else tomorrow.
    ['anything from Sam Whitlock before October', 'topic', 'from Sam Whitlock before October'],
    ['mail from marco in the last week about bikes', 'topic', 'mail from marco in the last week'],
    ['dogs and photos of cats', 'topic', 'photos'],
    ['anything from Sam Whitlock before October', 'since', 'anything from Sam Whitlock'],
    // "The last week" would be another date: "the" goes with what it was said of.
    ['the party last week', 'topic', 'last week'],
    ['photos of the kids at the beach last year', 'topic', 'photos last year'],
    // Not "june 5", which is that day.
    ['june tickets 5', 'topic', 'june'],
    ['photos of Dogs, cats', 'topic', 'photos'],
    ['photos, dogs', 'topic', 'photos'],
    ['invoice for November', 'topic', 'for November'],
    ['photos from tess about tess', 'from', 'photos about tess'],
    ['photos sent by me', 'from', 'photos'],
    ['photos since Sunday the 5th of June 2025', 'since', 'photos'],
    // "Did" goes with the name it is of, though a word is between.
    ['did aunt tess send photos', 'from', 'aunt photos'],
    // "What" leads to "photos", but says with "did we get" that they came.
    ['what photos did we get on sunday', 'has', 'what did we get on sunday'],
  ])('%s, without its %s: %s', (query, part, expected) => {
    expect(without(query, part)).toBe(expected)
  })

  it('a part changed goes where it was, and the rest is read as before', () => {
    expect(kind('unread photos from tess', 'pdf', 'PDFs')).toBe('unread PDFs from tess')
    expect(when('invoices from this week', 'last year')).toBe('invoices last year')
    expect(when('photos from tess this week about dogs', 'this year')).toBe('photos from tess this year about dogs')
    expect(when('from tess this week', 'in October')).toBe('from tess in October')
    expect(kind('photos of dogs', 'pdf', 'PDFs')).toBe('PDFs of dogs')
    expect(kind('emails with photos from tess', 'pdf', 'PDFs')).toBe('emails with PDFs from tess')
    // Where it was it would be another date ("in October 2025"), or make one of the rest ("june last year"): so at an end.
    expect(when('photos last week or 2025', 'in October')).toBe('photos or 2025 in October')
    expect(when('unread june last month', 'last year')).toBe('last year unread june')
    // Without "did", which leads to April, "send" would be what the mail is about.
    expect(when('what did April send', 'this month')).toBe('what did this month send')
    expect(rewritten('photos from me', { part: 'from', phrases: ['from Ada'], is: f => f.from?.label === 'Ada Lindqvist' })).toBe('photos from Ada')
  })

  it('knows the words a part came from where the reading parts, joins or changes them', () => {
    const said = (query: string, part: Part) => [...reading(query).said[part]]
    // A name ends inside its word: what is left of it is still that word.
    expect(said('from tess2 about dogs', 'from')).toEqual([0, 1])
    expect(said('from tess2 about dogs', 'topic')).toEqual([0, 1, 3])
    // Two months, each with the year's number in place of "last year".
    expect(said('since june last year, dogs july last year, cats', 'since')).toEqual([0, 1, 2, 3])
    expect(said('since june last year, dogs july last year, cats', 'topic')).toEqual([4, 5, 6, 7, 8])
  })

  it('a part the rest hangs on is changed where it is, though it can’t be taken away', () => {
    // "Before October" is when it came only with who it is from, and "sent" says nothing more only with a date.
    const from = (query: string, name: string) => rewritten(query, { part: 'from', phrases: [`from ${name}`], is: f => Boolean(f.from) })
    expect(from('from Sam Whitlock before October', 'Ada')).toBe('from Ada before October')
    expect(from('what did Ada send on Sunday', 'Tess')).toBe('from Tess on Sunday')
    expect(when('who sent the invoice last week', 'this year')).toBe('who sent the invoice this year')
    // Only the words that said it go: "with" and "emailed me" stay with what they are about.
    expect(from('emails from Ada with attachments before October', 'Tess')).toBe('emails from Tess with attachments before October')
    expect(from('from me before October', 'Tess')).toBe('from Tess before October')
    expect(from('what did my Ada send on Sunday', 'Tess')).toBe('from Tess on Sunday')
    expect(when('who emailed me yesterday', 'this year')).toBe('who emailed me this year')
    expect(when('mail that came in the last week', 'in October')).toBe('mail that came in October')
    // No one is "with": put beside Ada, it would leave her and pass for the change.
    expect(from('what did Ada send me before October', 'with')).toBeNull()
    // Nor would it be a change where other words still say the same one.
    expect(from('photos from me that I sent', 'with')).toBeNull()
  })

  it('what it says already, asked for again, leaves the words as they are', () => {
    expect(kind('pictures  from Tess', 'photo', 'photos')).toBe('pictures  from Tess')
    expect(when('invoice for November', 'in November')).toBe('invoice for November')
    expect(rewritten('sent by tess', { part: 'from', phrases: ['from Tess Calder'], is: f => Boolean(f.from) })).toBe('sent by tess')
  })

  it('a part added is said where it is read', () => {
    expect(kind('from tess', 'photo', 'photos')).toBe('photos from tess')
    expect(when('receipts', 'this month')).toBe('receipts this month')
    // At the end it would be a second "from", which isn't read.
    expect(rewritten('receipts from this year', { part: 'from', phrases: ['from Ada'], is: f => f.from?.label === 'Ada Lindqvist' })).toBe('from Ada receipts from this year')
    expect(rewritten('', { part: 'unread', phrases: ['unread'], is: f => f.unread === true })).toBe('unread')
  })

  // Every search in search.test.ts, those to come as well: understand('…'), and the rows of its tables.
  const tests = readFileSync(new URL('search.test.ts', import.meta.url), 'utf8')
  const quoted = /(['"])((?:(?!\1).)+)\1/
  const searches = [
    ...new Set([
      ...[...tests.matchAll(new RegExp(`(?:\\b(?:understand|read|ids|found|hits)\\(|\\[)${quoted.source}[,)]`, 'g'))].map(m => m[2]!),
      ...[...tests.matchAll(/of \[([^\]]+)\]/g)].flatMap(m => [...m[1]!.matchAll(new RegExp(quoted, 'g'))].map(q => q[2]!)),
    ]),
  ]
  /** [f]'s parts but for [part], a month's names aside. */
  const others = (f: Filters, part: Part) => {
    const { since } = f
    return JSON.stringify(PARTS.filter(p => p !== part).map(p => (p === 'since' ? since && [since.label, since.at, since.until] : f[p]) ?? null))
  }

  it('the words read as a part are it: without them, all the rest is read as before', () => {
    expect(searches.length).toBeGreaterThan(300)
    const odd: string[] = []
    for (const query of searches) {
      const { filters, said } = reading(query)
      const words = query.split(/\s+/).filter(Boolean)
      for (const part of PARTS.filter(p => asksFor(filters, p))) {
        const exact = (gone: ReadonlySet<number>) => {
          const f = understand(words.filter((_, i) => !gone.has(i)).join(' '))
          return !asksFor(f, part) && others(f, part) === others(filters, part)
        }
        // "Sent" and "came" say nothing more only beside a date or a sender: they may go with it.
        if (!exact(said[part]) && !exact(new Set([...said[part], ...said.came]))) odd.push(`${query} (${part})`)
        const given = rewritten(query, { part })
        if (given === null) continue
        expect(asksFor(understand(given), part), given).toBe(false)
        expect(others(understand(given), part), `${query} without its ${part}: ${given}`).toBe(others(filters, part))
      }
    }
    // Those the rest hangs on: a word that led to them is left and reads as another part, or a day or month is when it came
    // only beside who it is from. `rewritten` takes the leading word too, or gives null.
    expect(odd).toEqual([
      'from zelda in may (topic)',
      'from zelda new photos (topic)',
      'came on 29 February last year (since)',
      'the photos last year (has)',
      'the photos last month (has)',
      'the photos last week (has)',
      'from:ada@example.org on sunday (from)',
      'from:ada@example.org before june (from)',
      'what did they send on sunday (topic)',
    ])
  })

  it('is null where the words can’t say it, and never gives words that read otherwise', () => {
    // Said twice, apart: neither alone takes it away.
    expect(without('photos from tess pictures', 'has')).toBeNull()
    expect(rewritten('receipts', { part: 'from', phrases: ['from nobody-here'], is: f => Boolean(f.from) })).toBeNull()
    // Only what came from someone is before a month: without them it is what the mail is about.
    expect(without('anything from Sam before October', 'from')).toBeNull()
    for (const query of ['photos from tess this week about the dogs', 'unread invoices for November', 'what did tess send last month', 'flagged pdfs since june']) {
      const was = understand(query)
      for (const part of ['from', 'has', 'unread', 'flagged', 'since'] as const) {
        if (!was[part]) continue
        const words = without(query, part)
        if (words !== null) expect(chips(understand(words)), `${query} without ${part}`).toEqual(chips({ ...was, [part]: undefined }))
      }
    }
  })

  it('is quick with the longest words a smart mailbox takes', () => {
    const query = `photos from tess ${'word '.repeat(95)}`.trim()
    const began = performance.now()
    expect(without(query, 'unread')).toBeNull()
    expect(without(query, 'has')).toBe(query.slice('photos '.length))
    expect(performance.now() - began).toBeLessThan(2000)
  })

  it('reads the words again only a few times, however long: each reading looks through the whole address book', () => {
    let readings = 0
    const saved = [{ name: 'Mum', get also() { readings++; return [] }, addresses: ['anna@example.org'] }]
    const query = `photos from mum ${Array.from({ length: 60 }, (_, i) => `word${i}`).join(' ')}`
    expect(rewritten(query, { part: 'from' }, saved)).toBe(query.replace(' from mum', ''))
    expect(rewritten(query, { part: 'from', phrases: ['from nobody-here'], is: f => Boolean(f.from) }, saved)).toBeNull()
    expect(readings).toBeLessThan(60)
  })
})
