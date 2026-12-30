import { describe, expect, it } from 'vitest'
import { rewritten } from './rule'
import type { Part } from './rule'
import { chips, understand } from './search'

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
    expect(rewritten('photos from me', { part: 'from', phrases: ['from Ada'], is: f => f.from?.label === 'Ada Lindqvist' })).toBe('photos from Ada')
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
    expect(when('who emailed me yesterday', 'this year')).toBe('who emailed me this year')
    expect(when('mail that came in the last week', 'in October')).toBe('mail that came in October')
    // No one is "with": put beside Ada, it would leave her and pass for the change.
    expect(from('what did Ada send me before October', 'with')).toBeNull()
  })

  it('a part added is said where it is read', () => {
    expect(kind('from tess', 'photo', 'photos')).toBe('photos from tess')
    expect(when('receipts', 'this month')).toBe('receipts this month')
    // At the end it would be a second "from", which isn't read.
    expect(rewritten('receipts from this year', { part: 'from', phrases: ['from Ada'], is: f => f.from?.label === 'Ada Lindqvist' })).toBe('from Ada receipts from this year')
    expect(rewritten('', { part: 'unread', phrases: ['unread'], is: f => f.unread === true })).toBe('unread')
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
