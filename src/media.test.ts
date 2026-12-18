import { describe, expect, it } from 'vitest'
import { threadsIn } from './store'
import { person, THREADS } from './data'
import { filesIn, filesMatching, foundIn, MEDIA_WORDS, mediaKindOf, mediaEmpty, threadsOf } from './others'

// Media's own kind and search, over the made-up mail.
describe('filesMatching', () => {
  const all = filesIn(threadsIn(THREADS, 'media'))

  it('All with nothing typed is every file', () => {
    expect(filesMatching(all, 'all', '')).toEqual(all)
    expect(filesMatching(all, 'all', '   ')).toEqual(all)
  })

  it('a kind keeps only its files', () => {
    for (const kind of ['photo', 'document', 'file'] as const) {
      const found = filesMatching(all, kind, '')
      expect(found.every(f => mediaKindOf(f.file) === kind)).toBe(true)
      expect(found.length).toBe(all.filter(f => mediaKindOf(f.file) === kind).length)
    }
    expect(filesMatching(all, 'photo', '').length).toBeGreaterThan(0)
  })

  it('every word typed must be in the name, sender, caption or tags, case aside', () => {
    const first = all[0]!
    const word = first.file.name.split(/[\s._-]+/)[0]!
    expect(filesMatching(all, 'all', word.toUpperCase())).toContain(first)
    expect(filesMatching(all, 'all', `${word} zzzz-nothing`)).toEqual([])
  })

  it("only the first 12 words count, as the service's MediaSearch takes them, so the grid doesn't change when it answers", () => {
    expect(MEDIA_WORDS).toBe(12)
    const first = all[0]!
    const word = first.file.name.split(/[\s._-]+/)[0]!
    expect(filesMatching(all, 'all', [...Array(MEDIA_WORDS).fill(word), 'zzzz-nothing'].join(' '))).toContain(first)
  })

  it("finds a sender by address too, as the service's MediaSearch does", () => {
    const f = all.find(x => person(x.from).email.includes('@') && !person(x.from).name.toLowerCase().includes(person(x.from).email.split('@')[1]!.toLowerCase()))!
    const domain = person(f.from).email.split('@')[1]!
    expect(filesMatching(all, 'all', domain.toUpperCase())).toContain(f)
  })

  it('kind and words together narrow both ways', () => {
    const photo = all.find(f => f.file.kind === 'photo')!
    const word = photo.file.name.split(/[\s._-]+/)[0]!
    expect(filesMatching(all, 'photo', word)).toContain(photo)
    expect(filesMatching(all, 'document', word)).not.toContain(photo)
  })
  it('finds a file by its sender, caption and tags', () => {
    const f = all.find(x => x.file.caption && x.file.tags?.length)!
    expect(filesMatching(all, 'all', person(f.from).name.split(' ')[0]!)).toContain(f)
    expect(filesMatching(all, 'all', f.file.caption!.split(' ')[0]!)).toContain(f)
    expect(filesMatching(all, 'all', f.file.tags![0]!)).toContain(f)
  })
  it("finds a file by its message's subject", () => {
    const f = all.find(x => x.thread.subject.toLowerCase().includes('falls'))!
    expect(filesMatching(all, 'photo', 'falls')).toContain(f)
  })
})

describe("Media's grid, its list hidden", () => {
  const all = filesIn(threadsIn(THREADS, 'media'))

  it('Next and Previous message go through the messages of the files shown, each once, in their order', () => {
    const photos = filesMatching(all, 'photo', '')
    const order = threadsOf(photos)
    expect(new Set(order).size).toBe(order.length)
    expect(order[0]).toBe(photos[0]!.thread)
    expect(order).toEqual([...new Set(photos.map(f => f.thread))])
    expect(order.every(t => t.messages.some(m => m.attachments?.some(a => a.kind === 'photo')))).toBe(true)
  })

  it('empty, it says what goes there, or how to find more', () => {
    expect(mediaEmpty('all', ' ')).toMatch(/^No pictures or files yet\. .* show here\.$/)
    expect(mediaEmpty('photo', '')).toBe('No pictures or files match. Try All.')
    expect(mediaEmpty('all', 'zebra')).toBe('No pictures or files match. Try fewer words.')
    expect(mediaEmpty('document', 'zebra')).toBe('No pictures or files match. Try fewer words, or All.')
  })
})

describe('foundIn: the files the service found, as the grid shows them', () => {
  const media = threadsIn(THREADS, 'media')
  const all = filesIn(media)

  it("in the service's order, each found once, by id", () => {
    const ids = [all[2]!.file.id, all[0]!.file.id, 'not-here', all[1]!.file.id]
    expect(foundIn(media, ids)).toEqual([all[2], all[0], all[1]])
    expect(foundIn(media, [])).toEqual([])
  })

  it('leaves out a file whose thread has gone to the Trash since', () => {
    const f = all[0]!
    const moved = media.map(t => (t.id === f.thread.id ? { ...t, mailbox: 'trash' as const } : t))
    expect(foundIn(moved, [f.file.id])).toEqual([])
  })
})

describe('mediaKindOf', () => {
  const file = (name: string, kind: 'photo' | 'pdf' | 'file') => ({ id: name, name, kind, size: 1 }) as never
  it('documents are PDFs and office, text and spreadsheet files; the rest are other files', () => {
    expect(mediaKindOf(file('a.jpg', 'photo'))).toBe('photo')
    expect(mediaKindOf(file('Invoice.pdf', 'pdf'))).toBe('document')
    for (const n of ['Lease.docx', 'budget.XLSX', 'deck.pptx', 'notes.txt', 'rows.csv', 'letter.odt']) expect(mediaKindOf(file(n, 'file'))).toBe('document')
    for (const n of ['song.mp3', 'archive.zip', 'invite.ics']) expect(mediaKindOf(file(n, 'file'))).toBe('file')
    expect(mediaKindOf(file('scan', 'pdf'))).toBe('document')
    expect(mediaKindOf(file('README', 'file'))).toBe('file')
    expect(mediaKindOf(file('notes.txt.zip', 'file'))).toBe('file')
    expect(mediaKindOf(file('photo.pdf', 'photo'))).toBe('photo')
  })
})
