import { afterEach, describe, expect, it, vi } from 'vitest'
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
  sayKeptFiles,
  watchKeptFiles,
  quickLookKey,
  setDownloadChoice,
  step,
  whenFree,
} from './attachments'

const file = (over: Partial<Attachment>): Attachment => ({ id: 'f', name: 'IMG_1.jpg', kind: 'photo', size: '2 MB', tags: [], ...over })

afterEach(() => setDownloadChoice('recent'))

describe('the picture a file shows as', () => {
  const photo = file({ url: '/api/attachments/f/content', local: true })

  it('is its thumbnail whenever the service has one: a picture, or a PDF’s first page', () => {
    expect(pictureUrl({ ...photo, thumbUrl: '/api/attachments/f/thumb' })).toBe('/api/attachments/f/thumb')
    expect(pictureUrl(file({ kind: 'pdf', name: 'a.pdf', url: '/c', thumbUrl: '/t' }))).toBe('/t')
  })

  it('without one, is a thumbnail made as it is asked for, never the whole picture (#658)', () => {
    expect(pictureUrl(photo)).toBe('/api/attachments/f/thumb?make=1')
    expect(pictureUrl({ ...photo, local: false }, 'recent')).toBe('/api/attachments/f/thumb?make=1')
    // One to send is here already.
    expect(pictureUrl(file({ url: '/api/outgoing/f/content' }))).toBe('/api/outgoing/f/content')
  })

  it('never fetches a picture just to show it when files are fetched only when opened', () => {
    expect(pictureUrl({ ...photo, local: false }, 'opened')).toBeNull()
    expect(pictureUrl(photo, 'opened')).toBe('/api/attachments/f/thumb?make=1')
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
  const c = file({ id: 'c', name: 'notes.txt', kind: 'text', url: '/c', mimeType: 'text/plain' })

  it('shows a picture, a PDF’s pages, text as text, and otherwise what the file is', () => {
    expect(previewKind(a)).toBe('picture')
    expect(previewKind(b)).toBe('pdf')
    expect(previewKind(c)).toBe('text')
    // By the service's kind alone (which files are text, HTML never, is its FileKind's to say, tested there):
    // not the type or name, which the app no longer reads.
    expect(previewKind(file({ kind: 'text', name: 'data.CSV', url: '/d', mimeType: 'application/octet-stream' }))).toBe('text')
    expect(previewKind(file({ kind: 'file', name: 'notes.txt', url: '/e', mimeType: 'text/plain' }))).toBe('none')
    expect(previewKind(file({ kind: 'file', name: 'page.html', url: '/e', mimeType: 'text/html' }))).toBe('none')
    expect(previewKind(file({ kind: 'file', name: 'x.zip', url: '/e', mimeType: 'application/zip' }))).toBe('none')
    // Text not yet served (no url): nothing to open.
    expect(previewKind(file({ kind: 'text', name: 'a.txt' }))).toBe('none')
    // Made-up mail: its drawn picture, or nothing to open.
    expect(previewKind(file({ scene: { kind: 'sunset' } as never }))).toBe('picture')
    expect(previewKind(file({ kind: 'pdf', name: 'x.pdf' }))).toBe('none')
  })

  it('made-up mail keeps the kinds written for it: its photos are drawn, the rest have nothing to open', () => {
    const files = THREADS.flatMap(t => t.messages.flatMap(m => m.attachments ?? []))
    expect(new Set(files.map(f => f.kind))).toEqual(new Set(['photo', 'pdf']))
    for (const f of files) expect(previewKind(f)).toBe(f.kind === 'photo' && f.scene ? 'picture' : 'none')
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
    // One only in its message's text (#149).
    const small = { ...a, id: 'small' }
    expect(filesWith('small', [{ ...t, messages: [{ ...m, pictures: [small] }] }])).toEqual([small])
  })
})

describe('asking again while the service is busy drawing', () => {
  const answers = (...codes: number[]) => {
    const asked: string[] = []
    const f = (async (u: RequestInfo | URL) => {
      asked.push(String(u))
      return new Response(null, { status: codes.shift() ?? 500 })
    }) as typeof fetch
    return { f, asked }
  }
  const waits: number[] = []
  const wait = async (ms: number) => {
    waits.push(ms)
  }
  afterEach(() => {
    waits.length = 0
  })

  it('waits, then asks again until it is drawn', async () => {
    const { f, asked } = answers(503, 200)
    const res = await whenFree('/api/attachments/f/pages/3', f, wait)
    expect(res?.status).toBe(200)
    expect(asked).toEqual(['/api/attachments/f/pages/3', '/api/attachments/f/pages/3'])
    expect(waits).toEqual([1000, 2000])
  })

  it('gives up after a few tries, and at once on an answer that isn’t busy', async () => {
    const busy = answers(503, 503, 503, 503)
    expect(await whenFree('/p', busy.f, wait)).toBeNull()
    expect(busy.asked).toHaveLength(3)
    const gone = answers(404)
    expect((await whenFree('/p', gone.f, wait))?.status).toBe(404)
    expect(gone.asked).toHaveLength(1)
  })

  it('stops once the page is no longer shown', async () => {
    const { f, asked } = answers(503)
    expect(await whenFree('/p', f, wait, () => false)).toBeNull()
    expect(asked).toHaveLength(0)
  })
})

describe('files changed after they were opened from Mail (#819)', () => {
  afterEach(() => vi.unstubAllGlobals())
  const said = async (names: readonly string[] | null) => {
    vi.stubGlobal('mailNative', names && { keptFiles: async () => names })
    const words: string[] = []
    await sayKeptFiles(w => words.push(w))
    return words
  }
  it('are said to be in Downloads, by name when there is one, and nothing when there is none', async () => {
    expect(await said(['Plan (1).odt'])).toEqual(['“Plan (1).odt”, opened from Mail, may have been changed since, so Mail kept it in your Downloads folder.'])
    expect(await said(['a.odt', 'b.odt'])).toEqual(['2 files opened from Mail may have been changed since, so Mail kept them in your Downloads folder.'])
    expect(await said([])).toEqual([])
    // A browser tab opens no files in other apps.
    expect(await said(null)).toEqual([])
  })
  it('are said as Mail starts, and again as a sign-out keeps some', async () => {
    let kept = ['a.odt']
    let tell = () => {}
    const stop = vi.fn()
    vi.stubGlobal('mailNative', { keptFiles: async () => kept.splice(0), onFilesKept: (listener: () => void) => ((tell = listener), stop) })
    const words: string[] = []
    const stopped = watchKeptFiles(w => words.push(w))
    await vi.waitFor(() => expect(words).toHaveLength(1))
    kept = ['b.odt']
    tell()
    await vi.waitFor(() => expect(words).toHaveLength(2))
    expect(words[1]).toContain('“b.odt”')
    stopped()
    expect(stop).toHaveBeenCalled()
  })
})
