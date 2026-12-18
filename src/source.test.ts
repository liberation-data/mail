import { beforeEach, describe, expect, it, vi } from 'vitest'
import { ME } from './data'
import { SOURCE, toThreads } from './source'
import type { HitJson, MediaJson, ThreadJson, ThreadsJson } from './source'

// A made-up page as the Mail service answers /api/threads.
const thread = (over: Partial<ThreadJson>): ThreadJson => ({
  id: 'gmail:me@example.com:t:1',
  subject: 'Plans',
  mailbox: 'inbox',
  quiet: null,
  unread: true,
  flagged: false,
  hasAttachments: false,
  messageCount: 2,
  latest: { id: 'm2', from: { email: 'ada@example.org', name: 'Ada Lindqvist' }, to: [{ email: 'me@example.com', name: null }], at: '2026-12-15T09:00:00Z', snippet: 'See you then' },
  messages: [
    { id: 'm1', from: { email: 'Me@Example.com', name: 'Me' }, to: [{ email: 'ada@example.org', name: null }], cc: [{ email: 'bo@example.net', name: 'Bo' }], at: '2026-12-15T08:00:00Z', snippet: 'Saturday?', subject: 'Plans', hasAttachments: false },
    { id: 'm2', from: { email: 'ada@example.org', name: 'Ada Lindqvist' }, to: [{ email: 'me@example.com', name: null }], cc: [], at: '2026-12-15T09:00:00Z', snippet: 'See you then', subject: 'Re: Plans', hasAttachments: false },
  ],
  ...over,
})

describe('the Mail service as a source', () => {
  it('is the made-up mailbox unless asked for', () => {
    expect(SOURCE).toBe('fake')
  })

  it("gives the UI's threads: the account is ME, people by address, bodies are snippets", () => {
    const { threads, people } = toThreads([{ me: 'me@example.com', threads: [thread({})], next: null }])
    expect(threads).toHaveLength(1)
    const t = threads[0]!
    expect(t).toMatchObject({ id: 'gmail:me@example.com:t:1', subject: 'Plans', mailbox: 'inbox', unread: true, flagged: false, quiet: undefined })
    expect(t.messages.map(m => [m.from, m.to, m.body])).toEqual([
      [ME, ['ada@example.org', 'bo@example.net'], 'Saturday?'],
      ['ada@example.org', [ME], 'See you then'],
    ])
    // To and Cc together in `to`; `cc` says who was Cc, for the reader.
    expect(t.messages[0]!.cc).toEqual(['bo@example.net'])
    expect(t.messages[1]).not.toHaveProperty('cc')
    // A name seen once is kept.
    expect(people.find(p => p.id === 'ada@example.org')?.name).toBe('Ada Lindqvist')
    expect(people.find(p => p.id === 'bo@example.net')?.name).toBe('Bo')
    // A name's text-reversing controls are dropped, so it shows as it is written (senderCheck.ts).
    const turned = toThreads([{ me: 'me@example.com', threads: [thread({ messages: [{ ...thread({}).messages[1]!, from: { email: 'x@evil.test', name: 'paypal\u202Emoc.' } }] })], next: null }])
    expect(turned.threads[0]!.messages[0]!.fromName).toBe('paypalmoc.')
    expect(turned.people.find(p => p.id === 'x@evil.test')?.name).toBe('paypalmoc.')
  })

  it('takes each thread once across places, and leaves out what no list shows', () => {
    const page = { me: 'me@example.com', threads: [thread({}), thread({ id: 'spam', mailbox: 'spam' })], next: null }
    const { threads } = toThreads([page, { ...page, threads: [thread({ flagged: true })] }])
    expect(threads.map(t => t.id)).toEqual(['gmail:me@example.com:t:1'])
  })

  it('a thread without its messages shows its latest; a missing sender or recipient still names someone', () => {
    const { threads, people } = toThreads([
      { me: null, threads: [thread({ messages: [], latest: { id: null, from: null, to: [], at: null, snippet: null }, quiet: 'newsletter' })], next: null },
    ])
    const m = threads[0]!.messages[0]!
    expect(threads[0]!.quiet).toBe('newsletter')
    expect(m.from).toBe('unknown')
    expect(m.to).toEqual([ME])
    expect(people.find(p => p.id === 'unknown')?.name).toBe('Unknown sender')
  })
})

describe('files, places and bodies from the service', () => {
  it('a message lists its files, and a sent thread with a reply is in Sent as well', () => {
    const files = [
      { id: 'a1', name: 'Report.pdf', mimeType: 'application/pdf', size: 48_000, inline: false, local: true, thumb: true, kind: 'pdf' },
      { id: 'gmail:me@example.com:m:2:a:1', name: 'IMG_1.jpg', mimeType: 'image/jpeg', size: 2_400_000, inline: true, local: false, kind: 'photo' },
      { id: 'a3', name: 'data.csv', mimeType: 'text/csv', size: 900, inline: false, local: false, kind: 'text' },
    ]
    const t = thread({ inSent: true, messages: [{ ...thread({}).messages[1]!, attachments: files }] })
    const [got] = toThreads([{ me: 'me@example.com', threads: [t], next: null }]).threads
    expect(got!.also).toEqual(['sent'])
    expect(got!.messages[0]!.loaded).toBe(false)
    expect(got!.messages[0]!.attachments!.map(a => [a.kind, a.size, a.url])).toEqual([
      ['pdf', '47 KB', '/api/attachments/a1/content'],
      ['photo', '2.3 MB', '/api/attachments/gmail%3Ame%40example.com%3Am%3A2%3Aa%3A1/content'],
      ['text', '900 B', '/api/attachments/a3/content'],
    ])
    // A thumbnail only where the service made one; whether each is on this computer.
    expect(got!.messages[0]!.attachments!.map(a => [a.thumbUrl, a.local])).toEqual([
      ['/api/attachments/a1/thumb', true],
      [undefined, false],
      [undefined, false],
    ])
    // The kind is the service's alone (its FileKind, tested there): never the app's own reading of the type or name.
    // One the app doesn't know, or none (a service from before), is a file: Save… and Open, nothing drawn.
    const said = [
      { id: 'b1', name: 'Scan.jpg', mimeType: 'image/jpeg', size: 1, inline: false, local: true, kind: 'file' },
      { id: 'b2', name: 'notes.bin', mimeType: 'application/octet-stream', size: 1, inline: false, local: true, kind: 'text' },
      { id: 'b3', name: 'IMG_3.heic', mimeType: 'image/heic', size: 1, inline: false, local: true, kind: 'file' },
      { id: 'b4', name: 'Deck.pdf', mimeType: 'application/pdf', size: 1, inline: false, local: true },
      { id: 'b5', name: 'odd', mimeType: null, size: 1, inline: false, local: true, kind: 'hologram' },
    ]
    const [l] = toThreads([{ me: null, threads: [thread({ messages: [{ ...thread({}).messages[1]!, attachments: said }] })], next: null }]).threads
    expect(l!.messages[0]!.attachments!.map(a => a.kind)).toEqual(['file', 'text', 'file', 'file', 'file'])
    // A thread whose mailbox is Sent isn't "also" in it.
    expect(toThreads([{ me: null, threads: [thread({ mailbox: 'sent', inSent: true })], next: null }]).threads[0]!.also).toBeUndefined()
  })
})

/** A fetch that answers from a table of path prefixes, recording what was asked. */
const fakeFetch = (routes: Record<string, (url: string) => unknown>) => {
  const asked: string[] = []
  const f = (async (input: RequestInfo | URL) => {
    const url = String(input)
    asked.push(url)
    const route = Object.keys(routes).find(k => url.startsWith(k))
    if (!route) return new Response('{}', { status: 404 })
    return new Response(JSON.stringify(routes[route]!(url)), { status: 200 })
  }) as typeof fetch
  return { f, asked }
}

const page = (ids: string[], next: number | null, over: Partial<ThreadJson> = {}): ThreadsJson => ({
  me: 'me@example.com',
  threads: ids.map(id => thread({ id, ...over, messages: thread({}).messages.map(m => ({ ...m, id: `${id}-${m.id}` })) })),
  next,
  total: 250,
})

describe('the service, live', () => {
  let source: typeof import('./source')
  let store: typeof import('./store')
  beforeEach(async () => {
    vi.resetModules()
    source = await import('./source')
    store = await import('./store')
  })

  it('loads the first page of each place, then the next as a list is scrolled, once at a time', async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1', 'old2'], null),
      '/api/threads?place=inbox': () => page(['new1'], 1000),
      '/api/threads?place=': () => page([], null),
    })
    expect(await source.loadFromService(f)).toBe(true)
    expect(store.threadById('new1')).toBeDefined()
    expect(source.placeState('inbox')).toMatchObject({ next: 1000, total: 250 })
    // Scrolling fires often: one request, however many times it is asked while one runs.
    await Promise.all([source.loadMore('inbox', f), source.loadMore('inbox', f)])
    expect(asked.filter(u => u.includes('before=')).length).toBe(1)
    expect(['new1', 'old1', 'old2'].every(id => store.threadById(id))).toBe(true)
    // The end: no more pages to ask for.
    await source.loadMore('inbox', f)
    expect(asked.filter(u => u.includes('before=')).length).toBe(1)
    expect(asked.some(u => u.startsWith('/api/threads?place=media'))).toBe(true)
  })

  it('keeps each account’s count of a place, for its mailboxes under it in the sidebar', async () => {
    const { f } = fakeFetch({
      '/api/threads?place=inbox&limit=100&before=1000': () => ({ ...page(['old1'], null), totals: { 'ada@example.org': 3, 'bob@example.org': 2 } }),
      '/api/threads?place=inbox': () => ({ ...page(['new1'], 1000), totals: { 'ada@example.org': 2, 'bob@example.org': 1 } }),
      '/api/threads?place=': () => page([], null),
    })
    await source.loadFromService(f)
    expect(source.placeState('inbox')?.totals).toEqual({ 'ada@example.org': 2, 'bob@example.org': 1 })
    await source.loadMore('inbox', f)
    expect(source.placeState('inbox')?.totals).toEqual({ 'ada@example.org': 3, 'bob@example.org': 2 })
  })

  it('takes changes as the service sends them: new mail always, content only for threads it has', async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?ids=': url => {
        const ids = decodeURIComponent(url.split('ids=')[1]!).split(',')
        return { ...page(ids.filter(id => id !== 'gone'), null), missing: ids.filter(id => id === 'gone') }
      },
      '/api/threads?place=': () => page(['t1'], null),
    })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const stop = source.connectEvents(f, () => es as unknown as EventSource)
    listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
    listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['t1', 'elsewhere'] }) })
    await vi.waitFor(() => expect(store.threadById('t9')).toBeDefined())
    await vi.waitFor(() => expect(asked).toContain('/api/threads?ids=t1'))
    expect(asked.some(u => u.includes('elsewhere'))).toBe(false)
    // A thread the service says is gone leaves the list.
    listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t1', 'gone'] }) })
    await vi.waitFor(() => expect(asked).toContain('/api/threads?ids=t1,gone'))
    // The stream dropped and came back: the first pages again, for what changed meanwhile.
    const before = asked.filter(u => u.startsWith('/api/threads?place=inbox')).length
    listeners.error!({})
    listeners.open!({})
    await vi.waitFor(() => expect(asked.filter(u => u.startsWith('/api/threads?place=inbox')).length).toBe(before + 1))
    stop()
    expect(es.close).toHaveBeenCalled()
  })

  it("a thread's bodies come when it is opened, once", async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?place=': () => page(['t1'], null),
      '/api/threads/t1/bodies': () => ({
        thread: 't1',
        messages: [
          { id: 't1-m1', text: 'Saturday works.\n\nSee you', html: null, remoteImages: false, fetched: true },
          { id: 't1-m2', text: 'words', html: '<p>words</p>', remoteImages: true, fetched: true },
        ],
      }),
    })
    await source.loadFromService(f)
    await Promise.all([source.loadBodies('t1', f), source.loadBodies('t1', f)])
    expect(asked.filter(u => u.endsWith('/bodies')).length).toBe(1)
    const [m1, m2] = store.threadById('t1')!.messages
    expect(m1).toMatchObject({ body: 'Saturday works.\n\nSee you', loaded: true })
    expect(m1!.html).toBeUndefined()
    expect(m2).toMatchObject({ html: '<p>words</p>', remoteImages: true, loaded: true })
    await source.loadBodies('t1', f)
    expect(asked.filter(u => u.endsWith('/bodies')).length).toBe(1)
  })

  it('searches every body on the service, narrowed here by what it does not filter', async () => {
    const hit = (id: string, over: Partial<ThreadJson> = {}): HitJson => ({
      thread: thread({ id, ...over }),
      score: 3,
      messageId: `${id}-m2`,
      passage: 'the kiwi plan',
      from: { email: 'ada@example.org', name: 'Ada' },
      at: '2026-12-15T09:00:00Z',
    })
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [hit('h1'), hit('h2', { unread: false }), hit('h3', { mailbox: 'spam' })] }) })
    const found = await source.searchService({ topic: ['kiwi', 'plan'] }, undefined, f)
    expect(asked).toEqual(['/api/search?q=kiwi%20plan&limit=60'])
    expect(found.map(h => h.thread.id)).toEqual(['h1', 'h2'])
    expect(found[0]!.passage).toEqual({ text: 'the kiwi plan', from: 'ada@example.org', at: '2026-12-15T09:00:00Z' })
    // The threads found can be opened like any other.
    expect(store.threadById('h1')).toBeDefined()
    const unread = await source.searchService({ topic: ['kiwi'], unread: true }, new Set(['h2']), f)
    expect(unread.map(h => h.thread.id)).toEqual(['h1', 'h2'])
    expect((await source.searchService({ topic: ['kiwi'], has: 'pdf' }, undefined, f)).length).toBe(0)
  })

  it('a search by sender alone asks the service for their mail', async () => {
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [] }) })
    await source.searchService({ from: { label: 'ada@example.org', ids: ['ada@example.org'] }, topic: [] }, undefined, f)
    expect(asked).toEqual(['/api/search?q=&limit=200&from=ada%40example.org'])
    // With words too, the words are searched and the sender narrows here, as before.
    await source.searchService({ from: { label: 'Ada', ids: ['ada@example.org'] }, topic: ['kiwi'] }, undefined, f)
    expect(asked[1]).toBe('/api/search?q=kiwi&limit=200')
  })
})

describe("Media's own search on the service", () => {
  let source: typeof import('./source')
  let store: typeof import('./store')
  beforeEach(async () => {
    vi.resetModules()
    source = await import('./source')
    store = await import('./store')
  })

  /** A page of /api/media: each file on its thread's second message. */
  const media = (files: string[], next: string | null): MediaJson => ({
    me: 'me@example.com',
    threads: files.map(id => ({
      ...page([`t-${id}`], null).threads[0]!,
      hasAttachments: true,
      messages: page([`t-${id}`], null).threads[0]!.messages.map((m, i) => (i === 1 ? { ...m, attachments: [{ id, name: `${id}.pdf`, mimeType: 'application/pdf', size: 3, inline: false, local: true, kind: 'pdf' }] } : m)),
    })),
    files: files.map(id => ({ id, thread: `t-${id}`, message: `t-${id}-m2` })),
    next,
  })

  it('asks for a kind and words, then the next page as the grid scrolls, once at a time', async () => {
    const { f, asked } = fakeFetch({
      '/api/media?kind=document&q=lease%20deed&limit=60&before=c1': () => media(['f3', 'f2'], null),
      '/api/media?kind=document&q=lease%20deed': () => media(['f1', 'f2'], 'c1'),
    })
    await source.searchMedia('document', '  lease deed ', f)
    expect(asked).toEqual(['/api/media?kind=document&q=lease%20deed&limit=60'])
    expect(source.mediaFoundNow()).toMatchObject({ kind: 'document', query: 'lease deed', ids: ['f1', 'f2'], next: 'c1', loading: false })
    // The threads found can be opened like any other, each file on its message.
    expect(store.threadById('t-f1')!.messages[1]!.attachments!.map(a => a.id)).toEqual(['f1'])
    await Promise.all([source.moreMedia(f), source.moreMedia(f)])
    expect(asked.filter(u => u.includes('before=')).length).toBe(1)
    // Each file once, in the service's order.
    expect(source.mediaFoundNow()).toMatchObject({ ids: ['f1', 'f2', 'f3'], next: null, loading: false })
    // The end: nothing more to ask for.
    await source.moreMedia(f)
    expect(asked.length).toBe(2)
  })

  it('a page of the search before is dropped when another has answered meanwhile', async () => {
    let release: () => void = () => {}
    const held = new Promise<void>(r => (release = r))
    const { f } = fakeFetch({
      '/api/media?kind=photo&q=&limit=60&before=': () => media(['old2'], null),
      '/api/media?kind=photo': () => media(['old1'], 'c1'),
      '/api/media?kind=all&q=falls': () => media(['new1'], null),
    })
    const slow = (async (input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input).includes('before=')) await held
      return f(input, init)
    }) as typeof fetch
    await source.searchMedia('photo', '', f)
    const more = source.moreMedia(slow)
    await source.searchMedia('all', 'falls', f)
    release()
    await more
    expect(source.mediaFoundNow()).toMatchObject({ kind: 'all', query: 'falls', ids: ['new1'] })
  })

  it('a page that fails leaves what was found, to be asked for again', async () => {
    const { f } = fakeFetch({ '/api/media?kind=file&q=&limit=60&before=': () => media([], null), '/api/media?kind=file': () => media(['a'], 'c1') })
    await source.searchMedia('file', '', f)
    const failing = (async () => new Response('{}', { status: 500 })) as unknown as typeof fetch
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    await source.moreMedia(failing)
    expect(source.mediaFoundNow()).toMatchObject({ ids: ['a'], next: 'c1', loading: false })
    await expect(source.searchMedia('photo', '', failing)).rejects.toThrow('/api/media: HTTP 500')
    expect(source.mediaFoundNow()).toMatchObject({ kind: 'file' })
  })

  it('asked again as new mail comes, it keeps as many files as were scrolled to (up to 200)', async () => {
    const ids = (n: number, from = 0) => Array.from({ length: n }, (_, i) => `f${from + i}`)
    const { f, asked } = fakeFetch({
      '/api/media?kind=photo&q=&limit=60&before=c1': () => media(ids(10, 60), 'c2'),
      '/api/media?kind=photo&q=&limit=70': () => media(['new', ...ids(69)], 'c3'),
      '/api/media?kind=photo&q=&limit=60': () => media(ids(60), 'c1'),
      '/api/media?kind=photo&q=x': () => media([], null),
    })
    await source.searchMedia('photo', '', f)
    await source.moreMedia(f)
    expect(source.mediaFoundNow()!.ids.length).toBe(70)
    await source.searchMedia('photo', '', f)
    expect(asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=70')
    expect(source.mediaFoundNow()).toMatchObject({ ids: ['new', ...ids(69)], next: 'c3' })
    // Other words start again from a page.
    await source.searchMedia('photo', 'x', f)
    expect(asked.at(-1)).toBe('/api/media?kind=photo&q=x&limit=60')
  })

  it('a page cut short by how much the service reads, not by the end, is followed by the next', () => {
    const found = (n: number, next: string | null, loading = false, short = false) => ({ kind: 'photo' as const, query: '', ids: Array.from({ length: n }, (_, i) => `f${i}`), next, loading, short, seen: 0 })
    expect(source.mediaShort(found(0, 'c1'))).toBe(true)
    expect(source.mediaShort(found(59, 'c1'))).toBe(true)
    expect(source.mediaShort(found(60, 'c1'))).toBe(false)
    expect(source.mediaShort(found(3, null))).toBe(false)
    expect(source.mediaShort(found(3, 'c1', true))).toBe(true)
    expect(source.mediaShort(null)).toBe(false)
    // A later page that came back short (scrolled to, at the grid's end): no scroll is left to ask for the next.
    expect(source.mediaShort(found(70, 'c1', false, true))).toBe(true)
  })

  it('a page past the first that comes back short before the end says so, so the next is asked for at once', async () => {
    const ids = (n: number, from = 0) => Array.from({ length: n }, (_, i) => `f${from + i}`)
    const { f } = fakeFetch({
      '/api/media?kind=photo&q=&limit=60&before=c2': () => media(ids(60, 60), 'c3'),
      '/api/media?kind=photo&q=&limit=60&before=c1': () => media([], 'c2'),
      '/api/media?kind=photo&q=&limit=60': () => media(ids(60), 'c1'),
    })
    await source.searchMedia('photo', '', f)
    expect(source.mediaShort(source.mediaFoundNow())).toBe(false)
    await source.moreMedia(f)
    expect(source.mediaShort(source.mediaFoundNow())).toBe(true)
    await source.moreMedia(f)
    expect(source.mediaShort(source.mediaFoundNow())).toBe(false)
  })

  it('asked again past the 200 files a page holds, the files scrolled past it stay, so the grid keeps its place', async () => {
    const ids = (n: number, from = 0) => Array.from({ length: n }, (_, i) => `f${from + i}`)
    const { f, asked } = fakeFetch({
      '/api/media?kind=photo&q=&limit=60&before=c4': () => media(ids(60, 240), 'c5'),
      '/api/media?kind=photo&q=&limit=60&before=c3': () => media(ids(60, 180), 'c4'),
      '/api/media?kind=photo&q=&limit=60&before=c2': () => media(ids(60, 120), 'c3'),
      '/api/media?kind=photo&q=&limit=60&before=c1': () => media(ids(60, 60), 'c2'),
      '/api/media?kind=photo&q=&limit=200': () => media(['new', ...ids(199)], 'c9'),
      '/api/media?kind=photo&q=&limit=60': () => media(ids(60), 'c1'),
    })
    await source.searchMedia('photo', '', f)
    for (let i = 0; i < 4; i++) await source.moreMedia(f)
    expect(source.mediaFoundNow()!.ids.length).toBe(300)
    await source.searchMedia('photo', '', f)
    expect(asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=200')
    expect(source.mediaFoundNow()).toMatchObject({ ids: ['new', ...ids(300)], next: 'c5', loading: false })
  })

  it('asks again for new mail only once the search has answered, no page is loading and no short page is followed', async () => {
    const { f } = fakeFetch({ '/api/media?kind=photo&q=&limit=60&before=c1': () => media(['b'], null), '/api/media?kind=photo': () => media(['a'], 'c1') })
    expect(source.mediaStale(null)).toBe(false)
    await source.searchMedia('photo', '', f)
    const found = source.mediaFoundNow()!
    expect(source.mediaStale(found)).toBe(false)
    expect(source.mediaStale({ ...found, seen: found.seen - 1 })).toBe(false) // short: the next page comes first
    await source.moreMedia(f)
    const done = source.mediaFoundNow()!
    expect(source.mediaStale({ ...done, seen: done.seen - 1 })).toBe(true)
    expect(source.mediaStale({ ...done, seen: done.seen - 1, loading: true })).toBe(false)
  })

  it('a burst of changes during a big sync is told to Media at most once in a while, the last never lost', async () => {
    vi.useFakeTimers()
    try {
      const { f } = fakeFetch({
        '/api/threads?ids=': url => page(decodeURIComponent(url.split('ids=')[1]!).split(','), null),
        '/api/threads?place=': () => page(['t1'], null),
      })
      await source.loadFromService(f)
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      source.connectEvents(f, () => es as unknown as EventSource)
      const seen = source.mailSeenNow()
      for (let i = 0; i < 50; i++) {
        listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['t1'] }) })
        await vi.advanceTimersByTimeAsync(100)
      }
      // 5 s of changes: the first at once, then one each MAIL_SEEN_EVERY.
      expect(source.mailSeenNow() - seen).toBeLessThanOrEqual(1 + Math.ceil(5000 / source.MAIL_SEEN_EVERY))
      await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
      const last = source.mailSeenNow()
      await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY * 3)
      expect(source.mailSeenNow()).toBe(last)
      expect(last - seen).toBeGreaterThan(1)
    } finally {
      vi.useRealTimers()
    }
  })

  it('new mail, and files filled in on threads here, are told to a narrowed Media to ask again', async () => {
    vi.useFakeTimers()
    const { f } = fakeFetch({
      '/api/threads?ids=': url => page(decodeURIComponent(url.split('ids=')[1]!).split(','), null),
      '/api/threads?place=': () => page(['t1'], null),
    })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    source.connectEvents(f, () => es as unknown as EventSource)
    const seen = source.mailSeenNow()
    listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
    await vi.advanceTimersByTimeAsync(0)
    expect(source.mailSeenNow()).toBe(seen + 1)
    // Content of threads this window doesn't have: nothing for Media here.
    listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['elsewhere'] }) })
    listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['t1'] }) })
    await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
    expect(source.mailSeenNow()).toBe(seen + 2)
    // Back after a drop: whatever came meanwhile.
    listeners.error!({})
    listeners.open!({})
    await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
    expect(source.mailSeenNow()).toBe(seen + 3)
    vi.useRealTimers()
  })

  it('an aborted search changes nothing', async () => {
    const { f } = fakeFetch({ '/api/media': () => media(['x'], null) })
    const abort = new AbortController()
    const asked = source.searchMedia('photo', 'x', f, abort.signal)
    abort.abort()
    await asked
    expect(source.mediaFoundNow()).toBeNull()
  })
})

describe('earlier mail from a sender (first-time senders)', () => {
  it('counts the made-up mailbox’s own', async () => {
    // Fresh modules: a test before may have named the service's people, which then stand for everyone.
    vi.resetModules()
    const { earlierIn, earlierMail } = await import('./source')
    const { THREADS } = await import('./data')
    expect(earlierIn(THREADS, new Set(['noah']), '2100-01-01T00:00:00Z')).toBeGreaterThan(1)
    expect(earlierIn(THREADS, new Set(['noah']), '2000-01-01T00:00:00Z')).toBe(0)
    // The look-alike sender has nothing before its one message; Tess has mail from before now.
    const lookalike = THREADS.find(t => t.id === 't-lookalike')!.messages[0]!
    expect(await earlierMail('security@harbourbank-alerts.example', lookalike.at)).toBe(0)
    expect(await earlierMail('Tess@Harbourside.example', '2100-01-01T00:00:00Z')).toBeGreaterThan(0)
  })

  it('asks the service once an address and time, and again after a failure', async () => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    try {
      const source = await import('./source')
      expect(source.SOURCE).toBe('service')
      let fail = true
      const asked: string[] = []
      const f = (async (input: RequestInfo | URL) => {
        asked.push(String(input))
        if (fail) return new Response('{}', { status: 503 })
        return new Response(JSON.stringify({ address: 'x@example.org', earlier: 0 }), { status: 200 })
      }) as typeof fetch
      expect(await source.earlierMail('X@example.org', '2026-12-15T09:00:00.000Z', f)).toBeNull()
      fail = false
      expect(await source.earlierMail('x@example.org', '2026-12-15T09:00:00.000Z', f)).toBe(0)
      expect(await source.earlierMail('x@example.org', '2026-12-15T09:00:00.000Z', f)).toBe(0)
      expect(asked).toEqual([
        `/api/sender?address=x%40example.org&before=${Date.UTC(2026, 11, 15, 9)}`,
        `/api/sender?address=x%40example.org&before=${Date.UTC(2026, 11, 15, 9)}`,
      ])
      // It keeps a bounded number: the first is asked again after many others.
      for (let i = 0; i < 1000; i++) await source.earlierMail(`p${i}@example.org`, '2026-12-15T09:00:00.000Z', f)
      asked.length = 0
      await source.earlierMail('x@example.org', '2026-12-15T09:00:00.000Z', f)
      expect(asked).toHaveLength(1)
    } finally {
      vi.unstubAllEnvs()
      vi.resetModules()
    }
  })
})

describe('changes saved through the service', () => {
  it('sends a change CHANGE_CHUNK threads at a time, and names what failed, with why', async () => {
    const { sendChanges, CHANGE_CHUNK } = await import('./source')
    const ids = Array.from({ length: CHANGE_CHUNK * 2 + 1 }, (_, i) => `t${i}`)
    const bodies: { threads: string[]; mailbox: string }[] = []
    let call = 0
    const f = (async (_: RequestInfo | URL, init?: RequestInit) => {
      const body = JSON.parse(String(init!.body)) as { threads: string[]; mailbox: string }
      bodies.push(body)
      call++
      if (call === 1) return new Response(JSON.stringify({ failed: [{ id: 't3', error: 'That conversation is gone.' }] }), { status: 200 })
      if (call === 2) return new Response(JSON.stringify({ error: 'Only the Mail app can change mail.' }), { status: 403 })
      throw new TypeError('fetch failed')
    }) as typeof fetch
    const failed = await sendChanges(ids, { mailbox: 'archive' }, f)
    expect(bodies.map(b => b.threads.length)).toEqual([CHANGE_CHUNK, CHANGE_CHUNK, 1])
    expect(bodies[0]!.mailbox).toBe('archive')
    expect(failed[0]).toEqual({ id: 't3', error: 'That conversation is gone.' })
    expect(failed.filter(x => x.error === 'Only the Mail app can change mail.').length).toBe(CHANGE_CHUNK)
    expect(failed.at(-1)).toEqual({ id: `t${CHANGE_CHUNK * 2}`, error: 'Mail couldn’t reach its service.' })
  })

  it('a refusal without words still says what the service answered', async () => {
    const { sendChanges } = await import('./source')
    const f = (async () => new Response('not json', { status: 502 })) as typeof fetch
    expect(await sendChanges(['t1'], { unread: false }, f)).toEqual([{ id: 't1', error: 'The Mail service said no (HTTP 502).' }])
  })
  it('keeps a message\'s Message-ID, and a conversation only when it is not the thread\'s own', () => {
    const joined = thread({ id: 'gmail:me@example.com:t:2', conversation: 'gmail:me@example.com:t:1', messages: [{ ...thread({}).messages[0]!, messageId: '<a@example.org>' }] })
    const alone = thread({ id: 'gmail:me@example.com:t:3', conversation: 'gmail:me@example.com:t:3' })
    const { threads } = toThreads([{ me: 'me@example.com', threads: [joined, alone, thread({})], next: null }])
    expect(threads.map(t => t.conversation)).toEqual(['gmail:me@example.com:t:1', undefined, undefined])
    expect(threads[0]!.messages[0]!.messageId).toBe('<a@example.org>')
    expect(threads[2]!.messages[0]).not.toHaveProperty('messageId')
  })
})
