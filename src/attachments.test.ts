import { afterEach, describe, expect, it } from 'vitest'
import type { Attachment, Thread } from './data'
import { THREADS } from './data'
import {
  downloadChoice,
  filesWith,
  isDownloadChoice,
  loadDownloadChoice,
  lookAt,
  pictureUrl,
  position,
  previewKind,
  quickLookKey,
  setDownloadChoice,
  step,
} from './attachments'

const file = (over: Partial<Attachment>): Attachment => ({ id: 'f', name: 'IMG_1.jpg', kind: 'photo', size: '2 MB', tags: [], ...over })

afterEach(() => setDownloadChoice('recent'))

describe('the picture a file shows as', () => {
  const photo = file({ url: '/api/attachments/f/content', local: true })

  it('is its thumbnail whenever the service has one: a picture, or a PDF’s first page', () => {
    expect(pictureUrl({ ...photo, thumbUrl: '/api/attachments/f/thumb' })).toBe('/api/attachments/f/thumb')
    expect(pictureUrl(file({ kind: 'pdf', name: 'a.pdf', url: '/c', thumbUrl: '/t' }))).toBe('/t')
  })

  it('falls back to the picture itself, as before thumbnails', () => {
    expect(pictureUrl(photo)).toBe('/api/attachments/f/content')
    expect(pictureUrl({ ...photo, local: false }, 'recent')).toBe('/api/attachments/f/content')
  })

  it('never fetches a picture just to show it when files are fetched only when opened', () => {
    expect(pictureUrl({ ...photo, local: false }, 'opened')).toBeNull()
    expect(pictureUrl(photo, 'opened')).toBe('/api/attachments/f/content')
    setDownloadChoice('opened')
    expect(pictureUrl({ ...photo, local: false })).toBeNull()
  })

  it('is none for a PDF or another file with no thumbnail: its kind is drawn instead', () => {
    expect(pictureUrl(file({ kind: 'pdf', name: 'a.pdf', url: '/c' }))).toBeNull()
    expect(pictureUrl(file({ kind: 'file', name: 'a.zip', url: '/c' }))).toBeNull()
    // Made-up mail has no url.
    expect(pictureUrl(file({}))).toBeNull()
  })
})

describe('Download attachments', () => {
  it('knows its three choices only', () => {
    for (const v of ['all', 'recent', 'opened']) expect(isDownloadChoice(v)).toBe(true)
    for (const v of ['everything', null, 1, undefined]) expect(isDownloadChoice(v)).toBe(false)
  })

  it('is read from the service at start, and a bad answer leaves the default', async () => {
    const answer = (body: unknown, status = 200) => (async () => new Response(JSON.stringify(body), { status })) as unknown as typeof fetch
    await loadDownloadChoice(answer({ downloadAttachments: 'all' }))
    expect(downloadChoice()).toBe('all')
    setDownloadChoice('recent')
    await loadDownloadChoice(answer({ downloadAttachments: 'nonsense' }))
    expect(downloadChoice()).toBe('recent')
    await loadDownloadChoice(answer({}, 503))
    expect(downloadChoice()).toBe('recent')
    await loadDownloadChoice((async () => Promise.reject(new TypeError('offline'))) as unknown as typeof fetch)
    expect(downloadChoice()).toBe('recent')
  })
})

describe('Quick Look', () => {
  const a = file({ id: 'a', name: 'a.jpg', url: '/a' })
  const b = file({ id: 'b', name: 'b.pdf', kind: 'pdf', url: '/b' })
  const c = file({ id: 'c', name: 'notes.txt', kind: 'file', url: '/c', mimeType: 'text/plain' })

  it('shows a picture, a PDF’s pages, text as text, and otherwise what the file is', () => {
    expect(previewKind(a)).toBe('picture')
    expect(previewKind(b)).toBe('pdf')
    expect(previewKind(c)).toBe('text')
    expect(previewKind(file({ kind: 'file', name: 'data.CSV', url: '/d', mimeType: 'application/octet-stream' }))).toBe('text')
    // HTML someone sent is never drawn as a page, nor shown as text.
    expect(previewKind(file({ kind: 'file', name: 'page.html', url: '/e', mimeType: 'text/html' }))).toBe('none')
    expect(previewKind(file({ kind: 'file', name: 'x.zip', url: '/e', mimeType: 'application/zip' }))).toBe('none')
    // Made-up mail: its drawn picture, or nothing to open.
    expect(previewKind(file({ scene: { kind: 'sunset' } as never }))).toBe('picture')
    expect(previewKind(file({ kind: 'pdf', name: 'x.pdf' }))).toBe('none')
  })

  it('steps through the message’s files with the arrows, held at the ends', () => {
    const files = [a, b, c]
    expect(step(files, 'a', 1)).toBe(b)
    expect(step(files, 'c', 1)).toBe(c)
    expect(step(files, 'a', -1)).toBe(a)
    expect(step(files, 'gone', 1)).toBeNull()
    expect(position(files, 'b')).toBe('2 of 3')
    expect(position([a], 'a')).toBe('')
  })

  it('answers the arrows, and closes with Escape or Space', () => {
    expect(quickLookKey('ArrowRight')).toBe('on')
    expect(quickLookKey('ArrowDown')).toBe('on')
    expect(quickLookKey('ArrowLeft')).toBe('back')
    expect(quickLookKey('ArrowUp')).toBe('back')
    expect(quickLookKey('Escape')).toBe('close')
    expect(quickLookKey(' ')).toBe('close')
    expect(quickLookKey('Enter')).toBeNull()
  })

  it('finds a file’s companions: those it was opened with, else its message’s', () => {
    const route = lookAt([a, b], 'b')
    expect(route).toBe('b')
    expect(filesWith('b', [])).toEqual([a, b])
    const t: Thread = THREADS.find(x => x.messages.some(m => (m.attachments?.length ?? 0) > 1))!
    const m = t.messages.find(x => (x.attachments?.length ?? 0) > 1)!
    expect(filesWith(m.attachments![1]!.id, THREADS)).toBe(m.attachments)
    expect(filesWith('nowhere', THREADS)).toEqual([])
  })
})
