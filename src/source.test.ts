import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { addPeople, knownPeople, ME, person } from './data'
import { replyRecipients } from './compose'
import { draftFromElsewhere } from './drafts'
import { isDomainIcon, refreshThreads, SOURCE, toThreads } from './source'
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

  it('gives a message its Reply-To, and Reply all keeps To and Cc apart, none of your addresses in either (#272)', () => {
    const ada = { email: 'ada@example.org', name: 'Ada' }
    const bo = { email: 'bo@example.net', name: 'Bo' }
    const cy = { email: 'cy@example.net', name: null }
    const alias = { email: 'Me.Too@Example.com', name: 'Me' }
    const at = '2026-12-15T09:00:00Z'
    const page = (messages: ThreadJson['messages']) =>
      toThreads([{ me: 'me@example.com', mine: ['me@example.com', 'me.too@example.com'], threads: [thread({ messages })], next: null }])
    const asked = (messages: ThreadJson['messages']) => {
      const { threads, people } = page(messages)
      addPeople(people)
      return threads[0]!
    }
    // Sent to you and Bo, Cc you (by your other address) and Cy, Reply-To a list.
    const t = asked([{ id: 'm1', from: ada, to: [{ email: 'me@example.com', name: null }, bo], cc: [alias, cy], replyTo: [{ email: 'List@Example.org', name: null }], at, snippet: 'Ride?', subject: 'Ride', hasAttachments: false }])
    expect(t.messages[0]!.replyTo).toEqual(['list@example.org'])
    expect(replyRecipients('replyAll', t)).toEqual({ to: 'list@example.org, bo@example.net', cc: 'cy@example.net' })
    expect(replyRecipients('reply', t)).toEqual({ to: 'list@example.org', cc: '' })
    // None: no Reply-To, so the sender.
    const plain = asked([{ id: 'm1', from: ada, to: [bo], cc: [alias, cy], at, snippet: 'Ride?', subject: 'Ride', hasAttachments: false }])
    expect(plain.messages[0]).not.toHaveProperty('replyTo')
    expect(replyRecipients('replyAll', plain)).toEqual({ to: 'ada@example.org, bo@example.net', cc: 'cy@example.net' })
    // Your own sent message, from your other address: its To and its Cc as they were; one in both stays in To.
    const own = asked([{ id: 'm1', from: alias, to: [ada, bo], cc: [bo, cy, { email: 'me@example.com', name: null }], at, snippet: 'Ride?', subject: 'Ride', hasAttachments: false }])
    expect(replyRecipients('replyAll', own)).toEqual({ to: 'ada@example.org, bo@example.net', cc: 'cy@example.net' })
  })

  it('whom only Junk names is shown by that name and no more, and a name given there never takes another’s place (#850)', async () => {
    const from = (id: string, mailbox: string, email: string, name: string) =>
      thread({ id, mailbox, messages: [{ ...thread({}).messages[1]!, id: `${id}-m`, from: { email, name } }] })
    const take = (...threads: ThreadJson[]) =>
      refreshThreads(threads.map(t => t.id), vi.fn(async () => Response.json({ me: 'me@example.com', threads, next: null })) as unknown as typeof fetch)
    const known = (email: string) => knownPeople().some(p => p.email === email)
    await take(from('a', 'inbox', 'gus@bank.example', 'Gus Hale'))
    await take(from('b', 'spam', 'gus@bank.example', 'Prize Office'), from('c', 'spam', 'win@prizes.example', 'Prizes'))
    expect(person('gus@bank.example').name).toBe('Gus Hale')
    expect(person('win@prizes.example').name).toBe('Prizes')
    expect([known('gus@bank.example'), known('win@prizes.example')]).toEqual([true, false])
    // In one answer too, whichever comes first; and out of Junk, they are someone as any other.
    await take(from('d', 'spam', 'ivy@bank.example', 'Prize Office'), from('e', 'inbox', 'ivy@bank.example', 'Ivy Lunn'), from('c', 'inbox', 'win@prizes.example', 'Prizes'))
    expect(person('ivy@bank.example').name).toBe('Ivy Lunn')
    expect(known('win@prizes.example')).toBe(true)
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

  it("a draft made elsewhere keeps its own subject and addresses, the account's own too: Compose writes to them", () => {
    const m = { ...thread({}).messages[0]!, to: [{ email: 'Me@example.com', name: 'Me' }, { email: 'ada@example.org', name: 'Ada' }], subject: null, draft: true }
    const [t] = toThreads([{ me: 'me@example.com', threads: [thread({ subject: null, messages: [m, { ...m, id: 'm3', draft: undefined }] })], next: null }]).threads
    expect(t!.messages[0]).toMatchObject({ draft: true, written: { subject: '', to: 'Me@example.com, ada@example.org', cc: 'bo@example.net' } })
    expect(t!.messages[1]).not.toHaveProperty('written')
    expect(t!.messages[0]!.written).not.toHaveProperty('answers')
    // The message it is a reply to, as the service names it.
    const answers = { id: 'gmail:me@example.com:m:1', thread: 'gmail:me@example.com:t:1' }
    expect(toThreads([{ me: 'me@example.com', threads: [thread({ messages: [{ ...m, answers }] })], next: null }]).threads[0]!.messages[0]!.written?.answers).toEqual(answers)
    expect(draftFromElsewhere('m1', { thread: t!, message: t!.messages[0]! })).toMatchObject({ to: 'Me@example.com, ada@example.org', cc: 'bo@example.net', subject: '' })
  })

  it('takes each thread once across places, and leaves out what no list shows', () => {
    const page = { me: 'me@example.com', threads: [thread({}), thread({ id: 'other', mailbox: 'snoozed' })], next: null }
    const { threads } = toThreads([page, { ...page, threads: [thread({ flagged: true })] }])
    expect(threads.map(t => t.id)).toEqual(['gmail:me@example.com:t:1'])
  })

  it('says who has a conversation in Quiet, as the service sorts it, you as Me (#428)', () => {
    const from = (email: string) => toThreads([{ me: 'me@example.com', threads: [thread({ quiet: 'newsletter', quietFrom: { email, name: 'Cy' } })], next: null }]).threads[0]!.quietFrom
    expect(from('Cy@example.net')).toBe('cy@example.net')
    expect(from('me@example.com')).toBe(ME)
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

const page = (ids: string[], next: string | null, over: Partial<ThreadJson> = {}): ThreadsJson => ({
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

  it('hands a page\'s end back whole, whatever its thread\'s id holds (an address with a +, a &)', async () => {
    const cursor = '1000:gmail:ada+work&co@example.org:t:1'
    const { f, asked } = fakeFetch({
      [`/api/threads?place=inbox&limit=100&before=${encodeURIComponent(cursor)}`]: () => page(['old1'], null),
      '/api/threads?place=inbox': url => (url.includes('before=') ? page([], null) : page(['new1'], cursor)),
      '/api/threads?place=': () => page([], null),
    })
    await source.loadFromService(f)
    await source.loadMore('inbox', f)
    expect(store.threadById('old1')).toBeDefined()
    expect(asked.filter(u => u.includes('before='))).toEqual([`/api/threads?place=inbox&limit=100&before=${encodeURIComponent(cursor)}`])
  })

  it('loads the first page of each place, then the next as a list is scrolled, once at a time', async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1', 'old2'], null),
      '/api/threads?place=inbox': () => page(['new1'], '1000'),
      '/api/threads?place=': () => page([], null),
    })
    expect(await source.loadFromService(f)).toBe(true)
    expect(store.threadById('new1')).toBeDefined()
    expect(source.placeState('inbox')).toMatchObject({ next: '1000', total: 250 })
    // Scrolling fires often: one request, however many times it is asked while one runs.
    await Promise.all([source.loadMore('inbox', f), source.loadMore('inbox', f)])
    expect(asked.filter(u => u.includes('before=')).length).toBe(1)
    expect(['new1', 'old1', 'old2'].every(id => store.threadById(id))).toBe(true)
    // The end: no more pages to ask for.
    await source.loadMore('inbox', f)
    expect(asked.filter(u => u.includes('before=')).length).toBe(1)
    expect(asked.some(u => u.startsWith('/api/threads?place=media'))).toBe(true)
  })

  it('shows each place as soon as its first page comes, not when the slowest has (issue #37)', async () => {
    let trashAnswers: () => void = () => {}
    const trashAsked = new Promise<void>(r => (trashAnswers = r))
    const routes: Record<string, (url: string) => unknown> = {
      '/api/threads?place=inbox': () => page(['in1'], null),
      '/api/threads?place=': () => page([], null),
    }
    const { f: quick } = fakeFetch(routes)
    // Trash answers only when told: the Inbox must not wait for it.
    const f = (async (input: RequestInfo | URL) => {
      if (String(input).startsWith('/api/threads?place=trash')) await trashAsked
      return quick(input)
    }) as typeof fetch
    store.replaceThreads([])
    const loading = source.loadFromService(f)
    expect(source.placeState('inbox')).toBeUndefined()
    await vi.waitFor(() => expect(store.threadById('in1')).toBeDefined())
    expect(source.placeState('inbox')).toMatchObject({ total: 250 })
    expect(source.placeState('trash')).toBeUndefined()
    trashAnswers()
    expect(await loading).toBe(true)
    expect(source.placeState('trash')).toMatchObject({ total: 250 })
  })

  it('what the window loads while other places’ first pages are still coming stays (more of the Inbox, a search)', async () => {
    let trashAnswers: () => void = () => {}
    const trashAsked = new Promise<void>(r => (trashAnswers = r))
    const { f: quick } = fakeFetch({
      '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1'], null),
      '/api/threads?place=inbox': () => page(['new1'], '1000'),
      '/api/threads?place=': () => page([], null),
      '/api/search': () => ({ hits: [{ thread: page(['found'], null).threads[0], matched: [] }] }),
    })
    const f = (async (input: RequestInfo | URL) => {
      if (String(input).startsWith('/api/threads?place=trash')) await trashAsked
      return quick(input)
    }) as typeof fetch
    store.replaceThreads([])
    const loading = source.loadFromService(f)
    await vi.waitFor(() => expect(source.placeState('inbox')).toMatchObject({ next: '1000' }))
    // The Inbox scrolled to its end before Trash answered: its next page is asked for, and its cursor moves on.
    await source.loadMore('inbox', f)
    await source.searchService({ topic: ['found'] } as never, new Set(), f).catch(() => {})
    trashAnswers()
    await loading
    expect(store.threadById('old1')).toBeDefined()
    expect(store.threadById('found')).toBeDefined()
    expect(source.placeState('inbox')).toMatchObject({ next: null })
  })

  it('a place whose first page the service fails says so, not loading forever; a page later served clears it', async () => {
    let fail = true
    const { f } = fakeFetch({
      '/api/threads?place=trash': () => (fail ? undefined : page([], null)),
      '/api/threads?place=': () => page([], null),
    })
    const failing = (async (input: RequestInfo | URL) =>
      String(input).startsWith('/api/threads?place=trash') && fail ? new Response('{}', { status: 500 }) : f(input)) as typeof fetch
    expect(await source.loadFromService(failing)).toBe(false)
    expect(source.placeFailed('trash')).toBe(true)
    expect(source.placeFailed('inbox')).toBe(false)
    fail = false
    expect(await source.loadFromService(failing)).toBe(true)
    expect(source.placeFailed('trash')).toBe(false)
  })

  it('loaded afresh (an account signed out of), what no first page holds leaves; loaded again merged, it stays', async () => {
    const { f } = fakeFetch({ '/api/threads?place=inbox': () => page(['kept'], null), '/api/threads?place=': () => page([], null) })
    store.replaceThreads(toThreads([page(['gone'], null)]).threads)
    await source.loadFromService(f, true)
    expect(store.threadById('gone')).toBeDefined()
    await source.loadFromService(f)
    expect(store.threadById('gone')).toBeUndefined()
    expect(store.threadById('kept')).toBeDefined()
  })

  it('keeps each account’s count of a place, for its mailboxes under it in the sidebar', async () => {
    const { f } = fakeFetch({
      '/api/threads?place=inbox&limit=100&before=1000': () => ({ ...page(['old1'], null), totals: { 'ada@example.org': 3, 'bob@example.org': 2 } }),
      '/api/threads?place=inbox': () => ({ ...page(['new1'], '1000'), totals: { 'ada@example.org': 2, 'bob@example.org': 1 } }),
      '/api/threads?place=': () => page([], null),
    })
    await source.loadFromService(f)
    expect(source.placeState('inbox')?.totals).toEqual({ 'ada@example.org': 2, 'bob@example.org': 1 })
    await source.loadMore('inbox', f)
    expect(source.placeState('inbox')?.totals).toEqual({ 'ada@example.org': 3, 'bob@example.org': 2 })
  })

  it('a first page down through the message Mail was left on is asked for once, at start; the place’s paging goes on after it, and past it when started again', async () => {
    const ids = (from: number, to: number) => Array.from({ length: to - from }, (_, i) => `t${from + i}`)
    // Rows t0 to t999, t<i> before every cursor up to i.
    const { f, asked } = fakeFetch({
      '/api/threads?place=inbox': url => {
        const q = new URL(url, 'http://mail').searchParams
        const from = Number(q.get('before') ?? 0)
        const to = q.has('through') ? 850 : from + 100
        return page(ids(from, to), to < 1000 ? String(to) : null)
      },
      '/api/threads?place=': () => page([], null),
    })
    vi.stubGlobal('localStorage', { getItem: () => JSON.stringify({ place: 'inbox', threads: ['t799', 't,9'] }) })
    try {
      await source.loadFromService(f)
      expect(asked[0]).toBe('/api/threads?place=inbox&limit=100&through=t799,t%2C9')
      expect(source.placeState('inbox')).toMatchObject({ next: '850', holdsLeft: true })
      // Its count again: the plain first page, and the rest stays.
      await source.loadFromService(f, true)
      expect(source.placeState('inbox')?.next).toBe('850')
      // As changes may have been missed, the paging starts again: on past every page held, to the first with more.
      await source.loadFromService(f, true, true)
      expect(source.placeState('inbox')?.next).toBe('100')
      expect(store.threadById('t849')).toBeDefined()
      await source.loadMore('inbox', f)
      expect([store.threadById('t899')?.id, source.placeState('inbox')?.next]).toEqual(['t899', '900'])
      expect(asked.filter(u => u.includes('through=')).length).toBe(1)
    } finally {
      vi.unstubAllGlobals()
    }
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

  it('photos come to the address books (#828): the mail here from those they are of is asked for again, and has them', async () => {
    const HASH = 'a'.repeat(64)
    let photo: string | null = null
    const from = (id: string, email: string) => thread({ id, messages: [{ ...thread({}).messages![1]!, id: `${id}-m`, from: { email, name: null }, ...(email === 'ada@example.org' ? { photo } : {}) }] })
    const all = () => [from('t1', 'ada@example.org'), from('t2', 'bo@example.net')]
    const { f, asked } = fakeFetch({
      '/api/threads?ids=': url => ({ threads: all().filter(t => url.includes(t.id)), next: null }),
      '/api/threads?place=': () => ({ threads: all(), next: null }),
    })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const stop = source.connectEvents(f, () => es as unknown as EventSource)
    expect(store.threadById('t1')!.messages[0]!.photo).toBeUndefined()
    photo = HASH
    listeners.photos!({ data: JSON.stringify({ ids: ['ada@example.org', 'nobody@example.com'] }) })
    await vi.waitFor(() => expect(store.threadById('t1')!.messages[0]!.photo).toBe(`/api/pictures/${HASH}`))
    expect(asked.filter(u => u.startsWith('/api/threads?ids='))).toEqual(['/api/threads?ids=t1'])
    stop()
  })

  it('photos of your own address come to the mail from you (#828), and to mail that was on its way from further down', async () => {
    vi.useFakeTimers()
    try {
      const photo = 'a'.repeat(64)
      const from = (id: string, email: string, own?: string) => thread({ id, messages: [{ ...thread({}).messages[0]!, id: `${id}-m`, from: { email, name: null }, ...(own ? { photo: own } : {}) }] })
      let has: string | undefined
      let older = (_: ThreadsJson) => {}
      const { f, asked } = fakeFetch({
        '/api/threads?ids=': url => ({ me: 'me@example.com', threads: ['t1', 't2'].filter(id => url.includes(id)).map(id => from(id, id === 't1' ? 'Me@Example.com' : 'ada@example.org', has)), next: null }),
        '/api/threads?place=': url => ({ me: 'me@example.com', threads: url.includes('place=inbox') ? [from('t1', 'Me@Example.com', has)] : [], next: url.includes('place=inbox') ? '100' : null }),
      })
      const slow = ((url: string) => (url.includes('before=') ? new Promise<Response>(resolve => (older = p => resolve(new Response(JSON.stringify(p))))) : f(url))) as typeof fetch
      await source.loadFromService(slow)
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(slow, () => es as unknown as EventSource)
      const more = source.loadMore('inbox', slow)
      has = photo
      listeners.photos!({ data: JSON.stringify({ ids: ['me@example.com', 'ada@example.org'] }) })
      await vi.advanceTimersByTimeAsync(0)
      expect(asked.filter(u => u.includes('?ids='))).toEqual(['/api/threads?ids=t1'])
      expect(store.threadById('t1')!.messages[0]).toMatchObject({ from: ME, photo: `/api/pictures/${photo}` })
      // Asked for before the photos were read, it comes without.
      older({ me: 'me@example.com', threads: [from('t2', 'ada@example.org')], next: null })
      await more
      expect(store.threadById('t2')!.messages[0]!.photo).toBeUndefined()
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(store.threadById('t2')!.messages[0]!.photo).toBe(`/api/pictures/${photo}`)
      stop()
    } finally {
      vi.useRealTimers()
    }
  })

  it('guests’ answers counted (#244) are told by event, and as any after the stream opens again', async () => {
    const { f } = fakeFetch({ '/api/threads?place=': () => page(['t1'], null) })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const told = vi.fn()
    source.setAnswersTold(told)
    const stop = source.connectEvents(f, () => es as unknown as EventSource)
    listeners.answers!({ data: JSON.stringify({ ids: ['gmail:a@x.org:o:1'] }) })
    expect(told).toHaveBeenLastCalledWith(['gmail:a@x.org:o:1'])
    listeners.open!({})
    expect(told).toHaveBeenLastCalledWith(null)
    stop()
  })

  it('summaries written (#12) are told by event, and as any after the stream opens again', async () => {
    const { onSummaries } = await import('./summaryEvents')
    const { f } = fakeFetch({ '/api/threads?place=': () => page(['t1'], null) })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const told = vi.fn()
    const off = onSummaries(told)
    const stop = source.connectEvents(f, () => es as unknown as EventSource)
    listeners.summaries!({ data: JSON.stringify({ ids: ['c:1'] }) })
    expect(told).toHaveBeenLastCalledWith(['c:1'])
    listeners.open!({})
    expect(told).toHaveBeenLastCalledWith(null)
    off()
    stop()
  })

  it('all that is held is asked for again when whose mail is the person’s changed (#275), and not for another change of an account', async () => {
    const { f, asked } = fakeFetch({ '/api/threads?place=': () => page(['t1'], null) })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const stop = source.connectEvents(f, () => es as unknown as EventSource)
    const before = asked.length
    source.setAccountsTold(() => Promise.resolve(false))
    listeners.accounts!({ data: '{}' })
    await new Promise(r => setTimeout(r))
    expect(asked.length).toBe(before)
    source.setAccountsTold(() => Promise.resolve(true))
    listeners.accounts!({ data: '{}' })
    await vi.waitFor(() => expect(asked.slice(before).some(u => u.startsWith('/api/threads?place='))).toBe(true))
    stop()
  })

  it('mail the service says just arrived has the sound, and nothing else does: not mail changed, nor the pages again after a drop', async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?ids=': url => page(decodeURIComponent(url.split('ids=')[1]!).split(','), null),
      '/api/threads?place=': () => page(['t1'], null),
    })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
    const newMail = vi.fn()
    source.connectEvents(f, () => es as unknown as EventSource, newMail)
    listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
    listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['t1'] }) })
    listeners.error!({})
    listeners.open!({})
    await vi.waitFor(() => expect(store.threadById('t9')).toBeDefined())
    expect(newMail).not.toHaveBeenCalled()
    const before = asked.length
    listeners.threads!({ data: JSON.stringify({ kind: 'arrived', ids: ['t9'] }) })
    expect(newMail).toHaveBeenCalledOnce()
    // Its threads come with their own `mail` event: nothing is asked for again.
    expect(asked.slice(before).some(u => u.startsWith('/api/threads?ids='))).toBe(false)
  })

  it('a place’s count follows the mail that comes, though the stream never drops, and a change that could not be fetched is not lost', async () => {
    vi.useFakeTimers()
    try {
      let total = 5
      let failing = false
      const { f, asked } = fakeFetch({
        '/api/threads?ids=': url => {
          if (failing) throw new Error('busy')
          return page(decodeURIComponent(url.split('ids=')[1]!).split(','), null)
        },
        '/api/threads?place=': () => ({ ...page(failing ? ['t1', 'missed'] : ['t1'], null), total }),
      })
      await source.loadFromService(f)
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(f, () => es as unknown as EventSource)
      total = 6
      listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(source.placeState('inbox')?.total).toBe(6)
      // Nothing more came: nothing more is asked.
      const before = asked.length
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER * 5)
      expect(asked.length).toBe(before)
      failing = true
      vi.spyOn(console, 'warn').mockImplementation(() => {})
      listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['missed'] }) })
      await vi.advanceTimersByTimeAsync(0)
      expect(store.threadById('missed')).toBeUndefined()
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(store.threadById('missed')).toBeDefined()
      listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
      stop()
      const stopped = asked.length
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER * 2)
      expect(asked.length).toBe(stopped)
    } finally {
      vi.restoreAllMocks()
      vi.useRealTimers()
    }
  })

  it('a stream refused for good, as while the service is away, is opened again until it is back', async () => {
    vi.useFakeTimers()
    try {
      const { f, asked } = fakeFetch({ '/api/threads?place=': () => page(['t1'], null) })
      await source.loadFromService(f)
      const opened: { listeners: Record<string, (e: unknown) => void>; readyState: number; close: () => void }[] = []
      const open = () => {
        const listeners: Record<string, (e: unknown) => void> = {}
        const es = { listeners, readyState: 0, close: vi.fn(), addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l) }
        opened.push(es)
        return es as unknown as EventSource
      }
      const stop = source.connectEvents(f, open)
      // A drop: the browser asks again by itself.
      opened[0]!.listeners.error!({})
      await vi.advanceTimersByTimeAsync(source.REOPEN_AFTER * 3)
      expect(opened.length).toBe(1)
      // It got a 502: the browser gives up, Mail doesn't.
      for (const at of [0, 1]) {
        opened[at]!.readyState = 2
        opened[at]!.listeners.error!({})
        await vi.advanceTimersByTimeAsync(source.REOPEN_AFTER)
        expect(opened.length).toBe(at + 2)
      }
      const before = asked.length
      opened[2]!.listeners.open!({})
      await vi.advanceTimersByTimeAsync(0)
      expect(asked.slice(before).some(u => u.startsWith('/api/threads?place=inbox'))).toBe(true)
      opened[2]!.readyState = 2
      opened[2]!.listeners.error!({})
      stop()
      await vi.advanceTimersByTimeAsync(source.REOPEN_AFTER * 3)
      expect(opened.length).toBe(3)
    } finally {
      vi.useRealTimers()
    }
  })

  describe('what was missed while the stream was down (#93)', () => {
    const setUp = (byId: (ids: string[]) => ThreadsJson | null) => {
      const { f, asked } = fakeFetch({
        '/api/threads?ids=': url => byId(decodeURIComponent(url.split('ids=')[1]!).split(',')),
        '/api/threads?place=inbox': () => page(['top'], null),
        '/api/threads?place=': () => page([], null),
      })
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(f, () => es as unknown as EventSource)
      const ids = () => asked.filter(u => u.startsWith('/api/threads?ids=')).map(u => decodeURIComponent(u.split('ids=')[1]!).split(','))
      const drop = async () => {
        listeners.error!({})
        listeners.open!({})
        await vi.advanceTimersByTimeAsync(0)
      }
      return { stop, ids, drop }
    }
    beforeEach(() => {
      vi.useFakeTimers()
      store.replaceThreads([])
      store.mergeThreads(toThreads([page(['top', 'kept', 'gone'], null)]).threads)
    })
    afterEach(() => {
      vi.restoreAllMocks()
      vi.useRealTimers()
    })

    it('a conversation deleted meanwhile, below the first page, leaves; the rest stay, and the first page isn’t asked for twice', async () => {
      const { stop, ids, drop } = setUp(wanted => page(wanted.filter(id => id !== 'gone'), null))
      await drop()
      expect(ids()).toEqual([['kept', 'gone']])
      expect(store.allThreads().map(t => t.id).sort()).toEqual(['kept', 'top'])
      stop()
    })

    it('one put in the Trash here meanwhile, its saving still on its way, stays there', async () => {
      store.setChangeSink(() => new Promise(() => {}), () => {})
      store.moveTo(['kept'], 'trash')
      const { stop, drop } = setUp(wanted => page(wanted, null))
      await drop()
      expect(store.threadById('kept')!.mailbox).toBe('trash')
      stop()
    })

    it('no answer: nothing leaves, and they are asked for again later', async () => {
      vi.spyOn(console, 'warn').mockImplementation(() => {})
      let away = true
      const { stop, ids, drop } = setUp(wanted => (away ? null : page(wanted.filter(id => id !== 'gone'), null)))
      await drop()
      expect(store.allThreads()).toHaveLength(3)
      away = false
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(ids()).toHaveLength(2)
      expect(store.threadById('gone')).toBeUndefined()
      stop()
    })

    it('Media is told once they came too, as they replace the threads it had, an old file’s message among them', async () => {
      const { stop, drop } = setUp(wanted => page(wanted.filter(id => id !== 'gone'), null))
      const had: number[] = []
      const quiet = source.subscribeMail(() => had.push(store.allThreads().length))
      await drop()
      await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
      expect(had.at(-1)).toBe(2)
      quiet()
      stop()
    })

    describe('more held than one request takes', () => {
      const many = Array.from({ length: 250 }, (_, i) => `h${i}`)
      /** Each request by id waits until `answer` lets the oldest go. */
      const slow = () => {
        const waiting: (() => void)[] = []
        const { f } = fakeFetch({ '/api/threads?place=': () => page(['top'], null) })
        const byId: string[][] = []
        const down = { on: false }
        const fetcher = ((url: string) => {
          if (!url.startsWith('/api/threads?ids=')) return down.on ? Promise.reject(new TypeError('away')) : f(url)
          const ids = decodeURIComponent(url.split('ids=')[1]!).split(',')
          byId.push(ids)
          return new Promise(r => waiting.push(() => r(new Response(JSON.stringify(page(ids, null))))))
        }) as typeof fetch
        const listeners: Record<string, (e: unknown) => void> = {}
        const stop = source.connectEvents(fetcher, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }) as unknown as EventSource)
        const tell = async (kind: string, e: unknown = {}) => {
          listeners[kind]!(e)
          await vi.advanceTimersByTimeAsync(0)
        }
        const drop = async () => {
          await tell('error')
          await tell('open')
        }
        const answer = async () => {
          waiting.shift()!()
          await vi.advanceTimersByTimeAsync(0)
        }
        return { byId, waiting, down, stop, tell, drop, answer }
      }
      beforeEach(() => {
        store.replaceThreads([])
        store.mergeThreads(toThreads([page(many, null)]).threads)
      })

      it('all are asked for, each once, but not one an event brought meanwhile', async () => {
        const { byId, waiting, stop, tell, drop, answer } = slow()
        await drop()
        await tell('threads', { data: JSON.stringify({ kind: 'mail', ids: ['h249'] }) })
        while (waiting.length) await answer()
        expect(byId.map(ids => ids.length).sort((a, b) => a - b)).toEqual([1, 49, 100, 100])
        expect(new Set(byId.flat())).toEqual(new Set(many))
        stop()
      })

      it('another drop meanwhile: the later run asks for them all, and the earlier asks no more', async () => {
        const { byId, waiting, stop, drop, answer } = slow()
        await drop()
        await drop()
        while (waiting.length) await answer()
        expect(byId.map(ids => ids.length)).toEqual([100, 100, 100, 50])
        stop()
      })

      it('another drop meanwhile whose first pages fail: the earlier gives way, and all are asked for again later', async () => {
        vi.spyOn(console, 'warn').mockImplementation(() => {})
        const { byId, waiting, down, stop, drop, answer } = slow()
        await drop()
        down.on = true
        await drop()
        await answer()
        expect(byId).toHaveLength(1)
        down.on = false
        await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
        while (waiting.length) await answer()
        expect(new Set(byId.flat())).toEqual(new Set(many))
        expect(byId.slice(1).flat()).toHaveLength(250)
        stop()
      })

      it('stopped meanwhile: nothing more is asked', async () => {
        const { byId, stop, drop, answer } = slow()
        await drop()
        stop()
        await answer()
        expect(byId).toHaveLength(1)
      })
    })
  })

  describe('answers in order (#84)', () => {
    /** A fetch whose answers wait until told: `answer(prefix, body)` answers the oldest request still open for it. */
    const held = () => {
      const open: { url: string; resolve: (r: Response) => void }[] = []
      const asked: string[] = []
      const f = ((input: RequestInfo | URL) =>
        new Promise<Response>(resolve => {
          asked.push(String(input))
          open.push({ url: String(input), resolve })
        })) as typeof fetch
      const answer = async (prefix: string, body: unknown) => {
        const at = open.findIndex(r => r.url.startsWith(prefix))
        expect(at, `${prefix} asked for`).toBeGreaterThanOrEqual(0)
        const [r] = open.splice(at, 1)
        r!.resolve(new Response(JSON.stringify(body), { status: 200 }))
        await settle()
      }
      /** The first pages still asked for, the Inbox's as given and the others empty. */
      const pages = async (inbox: ThreadsJson) => {
        await answer('/api/threads?place=inbox&limit=100', inbox)
        for (const r of open.filter(x => /place=(?!inbox)/.test(x.url))) await answer(r.url, page([], null))
      }
      return { f, asked, answer, pages }
    }
    const settle = () => new Promise(r => setTimeout(r, 0))
    const stream = (f: typeof fetch) => {
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(f, () => es as unknown as EventSource, () => {})
      const tell = (kind: string) => (...ids: string[]) => listeners.threads!({ data: JSON.stringify({ kind, ids }) })
      return { listeners, stop, mail: tell('mail'), filled: tell('content') }
    }
    const there = (id: string) => store.threadById(id)
    beforeEach(() => store.replaceThreads([]))

    it('a first page asked for before a change was made and saved here comes after: the change stays', async () => {
      const { f, pages, answer } = held()
      store.setChangeSink(async () => [], ids => void source.refreshThreads(ids, f))
      store.mergeThreads(toThreads([page(['t1', 't2'], null)]).threads)
      const loading = source.loadFromService(f, true)
      store.moveTo(['t1'], 'trash')
      store.setFlagged(['t2'], true)
      await settle()
      await settle()
      await pages(page(['t1', 't2'], null))
      expect(await loading).toBe(true)
      expect(there('t1')!.mailbox).toBe('trash')
      expect(there('t2')!.flagged).toBe(true)
      // Asked for once they were saved, the service's word is taken, whatever it is.
      await answer('/api/threads?ids=t1', page(['t1'], null))
      expect(there('t1')!.mailbox).toBe('inbox')
    })

    it('files filled in while a conversation was on its way are asked for once it has come, as it was before them (#126)', async () => {
      const { f, asked, answer, pages } = held()
      const { filled, stop } = stream(f)
      const byId = () => asked.filter(u => u.includes('ids='))
      const loading = source.loadFromService(f)
      filled('t1', 'elsewhere')
      expect(byId()).toEqual([])
      await pages(page(['t1', 't2'], null))
      await loading
      expect(byId()).toEqual(['/api/threads?ids=t1'])
      const with1 = page(['t1'], null)
      await answer('/api/threads?ids=t1', { ...with1, threads: with1.threads.map(t => ({ ...t, subject: 'Filled in' })) })
      expect(there('t1')!.subject).toBe('Filled in')
      // Once; and not one asked for after it was filled in, which came with them.
      const later = source.refreshThreads(['elsewhere'], f)
      await answer('/api/threads?ids=elsewhere', page(['elsewhere'], null))
      await later
      expect(byId()).toEqual(['/api/threads?ids=t1', '/api/threads?ids=elsewhere'])
      stop()
    })

    it('filled in, then brought by an answer too old to be taken: one taken after it is still asked for again', async () => {
      const { f, asked, answer, pages } = held()
      const { mail, filled, stop } = stream(f)
      const searching = source.searchService({ topic: ['t1'] }, undefined, f)
      const loading = source.loadFromService(f)
      await pages(page([], null))
      await loading
      mail('t1')
      filled('t1')
      await answer('/api/search', { hits: page(['t1'], null).threads.map(thread => ({ thread, messages: [] })) })
      await searching
      expect(there('t1')).toBeUndefined()
      await answer('/api/threads?ids=t1', page(['t1'], null))
      expect(there('t1')).toBeDefined()
      expect(asked.filter(u => u.includes('ids='))).toEqual(['/api/threads?ids=t1', '/api/threads?ids=t1'])
      stop()
    })

    it('a whole mailbox filled in meanwhile: the newest are kept for a page on its way', async () => {
      const { f, asked, pages } = held()
      const { filled, stop } = stream(f)
      const loading = source.loadFromService(f)
      filled('first')
      filled(...Array.from({ length: source.FILLED_KEPT - 1 }, (_, i) => `x${i}`))
      filled('last')
      await pages(page(['first', 'last'], null))
      await loading
      expect(asked.filter(u => u.includes('ids='))).toEqual(['/api/threads?ids=last'])
      stop()
    })

    it('a first page that comes while a change is being saved leaves it, and so does one after it failed', async () => {
      const { f, pages } = held()
      let saved: (failed: { id: string; error: string }[]) => void = () => {}
      store.setChangeSink(() => new Promise(r => (saved = r)))
      store.mergeThreads(toThreads([page(['t1'], null, { unread: false })]).threads)
      const first = source.loadFromService(f, true)
      store.moveTo(['t1'], 'archive')
      await settle()
      await pages(page(['t1'], null, { unread: true }))
      await first
      expect(there('t1')!.mailbox).toBe('archive')
      const second = source.loadFromService(f, true)
      saved([{ id: 't1', error: 'no' }])
      await settle()
      await pages(page(['t1'], null, { mailbox: 'archive' }))
      await second
      expect(there('t1')!.mailbox).toBe('inbox')
    })

    it('a first page asked for before a changed thread was never replaces it, nor brings back one gone', async () => {
      const { f, pages, answer } = held()
      store.mergeThreads(toThreads([page(['t1', 'gone'], null)]).threads)
      const loading = source.loadFromService(f, true)
      const { mail, stop } = stream(f)
      mail('t1', 'gone')
      await answer('/api/threads?ids=', { ...page(['t1'], null, { unread: false, subject: 'Newer' }), missing: ['gone'] })
      expect(there('gone')).toBeUndefined()
      await pages(page(['t1', 'gone', 'other'], null, { subject: 'Older' }))
      await loading
      expect(there('t1')).toMatchObject({ unread: false, subject: 'Newer' })
      expect(there('gone')).toBeUndefined()
      expect(there('other')!.subject).toBe('Older')
      stop()
    })

    it('two answers for a thread that come the wrong way round: the one asked for last stays, there or gone', async () => {
      const { f, answer } = held()
      const ids = '/api/threads?ids=t1'
      const open: ((r: Response) => void)[] = []
      const later = (() => new Promise<Response>(r => open.push(r))) as typeof fetch
      const reply = (p: ThreadsJson) => new Response(JSON.stringify(p), { status: 200 })
      const both = [source.refreshThreads(['t1'], later), source.refreshThreads(['t1'], later)]
      open[1]!(reply(page(['t1'], null, { subject: 'Newer' })))
      await settle()
      // Gone, says the older.
      open[0]!(reply(page([], null)))
      await Promise.all(both)
      expect(there('t1')!.subject).toBe('Newer')
      // In order, each is taken: gone, then restored (Undo, or another device).
      const inOrder = [source.refreshThreads(['t1'], f), source.refreshThreads(['t1'], f)]
      await answer(ids, page([], null))
      expect(there('t1')).toBeUndefined()
      await answer(ids, page(['t1'], null, { subject: 'Restored' }))
      await Promise.all(inOrder)
      expect(there('t1')!.subject).toBe('Restored')
    })

    it('a search, older pages and Media asked for before a thread went don’t bring it back, nor list it', async () => {
      const { f, answer, pages } = held()
      const start = source.loadFromService(f)
      await pages(page(['t1'], '1000'))
      await start
      const found = source.searchService({ topic: ['plans'] }, undefined, f)
      const more = source.loadMore('inbox', f)
      const media = source.mediaPage(f, '/api/media?kind=all')
      const gone = source.refreshThreads(['t2'], f)
      await answer('/api/threads?ids=t2', page([], null))
      await gone
      await answer('/api/search', { hits: ['t1', 't2'].map(id => ({ thread: page([id], null).threads[0], score: 1, messageId: `${id}-m2`, passage: null, from: null, at: null })) })
      await answer('/api/threads?place=inbox&limit=100&before=1000', page(['t2', 't3'], null))
      await answer('/api/media', { me: 'me@example.com', threads: page(['t2'], null).threads, files: [], next: null })
      expect((await found).hits.map(h => h.thread.id)).toEqual(['t1'])
      await Promise.all([more, media])
      expect(there('t2')).toBeUndefined()
      expect(there('t3')).toBeDefined()
    })

    it('loaded afresh, an answer asked for before it brings nothing back, during or after', async () => {
      const { f, answer, pages } = held()
      const start = source.loadFromService(f)
      await pages(page(['kept'], '1000'))
      await start
      const during = source.refreshThreads(['signed-out-1'], f)
      const after = source.refreshThreads(['signed-out-2'], f)
      const more = source.loadMore('inbox', f)
      const fresh = source.loadFromService(f)
      await answer('/api/threads?ids=signed-out-1', page(['signed-out-1'], null))
      await answer('/api/threads?place=inbox&limit=100&before=', page(['signed-out-3'], null))
      await pages(page(['kept'], '2000'))
      expect(await fresh).toBe(true)
      await answer('/api/threads?ids=signed-out-2', page(['signed-out-2'], null))
      await Promise.all([during, after, more])
      expect(store.allThreads().map(t => t.id)).toEqual(['kept'])
      expect(source.placeState('inbox')).toMatchObject({ next: '2000', loading: false })
    })

    it('the first-message marks that come after a list page without them still fill in', async () => {
      const { f, answer } = held()
      const marked = page(['t1'], null)
      const marks = { ...marked, threads: marked.threads.map(t => ({ ...t, subject: 'Older', messages: t.messages.map((m, i) => ({ ...m, first: i === 0 })) })) }
      const starts = source.loadStarts(['t1'], f)
      store.mergeThreads(toThreads([page(['t1'], null)]).threads)
      await answer('/api/threads?ids=t1', marks)
      await starts
      expect(there('t1')!.messages.map(m => m.first)).toEqual([true, false])
      expect(there('t1')!.subject).toBe('Plans')
    })

    it('a place keeps its paging when its first page is loaded again, and its count follows; an older count never replaces it', async () => {
      const { f, answer, pages, asked } = held()
      const start = source.loadFromService(f)
      await pages(page(['t1'], '1000'))
      await start
      const more = source.loadMore('inbox', f)
      // The first page again while the next is on its way: the next is still asked for once.
      const reload = source.loadFromService(f, true)
      await answer('/api/threads?place=inbox&limit=100&before=1000', { ...page(['old1'], '500'), total: 7 })
      await more
      const last = source.loadFromService(f, true)
      await answer('/api/threads?place=inbox', { ...page(['t1'], '1000'), total: 8 })
      expect(source.placeState('inbox')).toMatchObject({ next: '500', total: 8, loading: false })
      await pages({ ...page(['t1'], '1000'), total: 9 })
      await Promise.all([reload, last])
      expect(source.placeState('inbox')).toMatchObject({ next: '500', total: 9 })
      // At the very bottom it stays there: nothing more is asked for.
      const end = source.loadMore('inbox', f)
      await answer('/api/threads?place=inbox&limit=100&before=500', page(['old2'], null))
      await end
      const again = source.loadFromService(f, true)
      await pages(page(['t1'], '1000'))
      await again
      await source.loadMore('inbox', f)
      expect(source.placeState('inbox')!.next).toBeNull()
      expect(asked.filter(u => u.includes('before='))).toHaveLength(2)
    })

    it('two reloads that answer the wrong way round: the count is the one asked for last', async () => {
      const open: { url: string; resolve: (r: Response) => void }[] = []
      const f = ((input: RequestInfo | URL) => new Promise<Response>(resolve => open.push({ url: String(input), resolve }))) as typeof fetch
      const loads = [source.loadFromService(f, true), source.loadFromService(f, true)]
      const inbox = open.filter(r => r.url.includes('place=inbox'))
      inbox[1]!.resolve(new Response(JSON.stringify({ ...page(['t1'], null), total: 2 })))
      await settle()
      for (const r of open) r.resolve(new Response(JSON.stringify({ ...page(['t1'], null), total: 1 })))
      await Promise.all(loads)
      expect(source.placeState('inbox')!.total).toBe(2)
    })

    it('two reloads that each start paging again and answer the wrong way round: it goes on from the one asked for last', async () => {
      const { f, answer, pages } = held()
      const start = source.loadFromService(f)
      await pages(page(['t1'], '1000'))
      await start
      const open: ((r: Response) => void)[] = []
      const inbox = ((input: RequestInfo | URL) =>
        String(input).includes('place=inbox') ? new Promise<Response>(r => open.push(r)) : Promise.resolve(new Response(JSON.stringify(page([], null))))) as typeof fetch
      const both = [source.loadFromService(inbox, true, true), source.loadFromService(inbox, true, true)]
      open[1]!(new Response(JSON.stringify(page(['t2'], '3000'))))
      await settle()
      open[0]!(new Response(JSON.stringify(page(['t1'], '2000'))))
      await Promise.all(both)
      expect(source.placeState('inbox')!.next).toBe('3000')
      const more = source.loadMore('inbox', f)
      await answer('/api/threads?place=inbox&limit=100&before=3000', page(['t1'], null))
      await more
    })

    it('paging started again goes on past the pages already here at one scroll, to what is new', async () => {
      const { f, asked } = fakeFetch({
        '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1'], '800'),
        '/api/threads?place=inbox&limit=100&before=800': () => page(['old2'], '600'),
        '/api/threads?place=inbox&limit=100&before=600': () => page(['old3'], '400'),
        '/api/threads?place=inbox&limit=100&before=400': () => page(['old4'], '200'),
        '/api/threads?place=': () => page(['t1'], '1000'),
      })
      await source.loadFromService(f)
      await source.loadMore('inbox', f)
      await source.loadMore('inbox', f)
      await source.loadFromService(f, true, true)
      expect(source.placeState('inbox')!.next).toBe('1000')
      await source.loadMore('inbox', f)
      expect(there('old3')).toBeDefined()
      expect(source.placeState('inbox')).toMatchObject({ next: '400', loading: false })
      // Then a page a scroll, as before.
      expect(asked.some(u => u.endsWith('before=400'))).toBe(false)
    })

    it('the rows down to a message further down (#109): asked for only when it is below the pages here; paging goes on after them, unless it started again since', async () => {
      const { f, answer, pages, asked } = held()
      const at = (t: string) => ({ ...thread({}).latest, at: t })
      const dated = (id: string, t: string) => ({ ...page([id], null).threads[0]!, latest: at(t), messages: [] })
      const of = (threads: ThreadJson[], next: string | null) => ({ ...page([], next), threads })
      const [top, end, low] = [dated('top', '2026-12-09T00:00:00.000Z'), dated('end', '2026-12-08T00:00:00.000Z'), dated('low', '2026-12-01T00:00:00.000Z')]
      const start = source.loadFromService(f)
      await pages(of([top, end], '8:end'))
      await start
      store.mergeThreads(toThreads([of([low], null)]).threads)
      const through = '/api/threads?place=inbox&limit=100&through='
      await source.loadThrough('inbox', ['end'], f)
      await source.loadThrough('inbox', ['gone'], f)
      expect(asked.filter(u => u.startsWith(through))).toEqual([])
      const reach = source.loadThrough('inbox', ['low'], f)
      // Nothing else is asked for meanwhile.
      await source.loadMore('inbox', f)
      await answer(through, of([top, end, low], '1:low'))
      await reach
      expect(source.placeState('inbox')).toMatchObject({ next: '1:low', loading: false, reaching: false })
      expect(asked.filter(u => /before=|through=/.test(u))).toHaveLength(1)
      const again = source.loadFromService(f, true, true)
      await pages(of([top, end], '8:end'))
      await again
      const slow = held()
      const late = source.loadThrough('inbox', ['low'], slow.f)
      const restart = source.loadFromService(f, true, true)
      await pages(of([top], '9:top'))
      await restart
      await slow.answer(through, of([top, end, low], '1:low'))
      await late
      expect(source.placeState('inbox')).toMatchObject({ next: '9:top', loading: false })
    })

    it('after a drop, when changes may have been missed, paging starts again; a page asked for before it doesn’t move it', async () => {
      const { f, answer, pages } = held()
      const start = source.loadFromService(f)
      await pages(page(['t1'], '1000'))
      await start
      const { listeners, stop } = stream(f)
      const more = source.loadMore('inbox', f)
      listeners.error!({})
      listeners.open!({})
      await answer('/api/threads?place=inbox&limit=100&before=1000', page(['old1'], '500'))
      await more
      const late = source.loadMore('inbox', f)
      await pages(page(['t9'], '3000'))
      expect(source.placeState('inbox')).toMatchObject({ next: '3000', loading: false })
      await answer('/api/threads?place=inbox&limit=100&before=500', page(['old2'], null))
      await late
      expect(there('old2')).toBeDefined()
      expect(source.placeState('inbox')).toMatchObject({ next: '3000', loading: false })
      stop()
    })
  })

  it('a minute after mail changes, a place goes on from where it was; after a change that could not be fetched, from its second page', async () => {
    vi.useFakeTimers()
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    try {
      let failing = false
      let down = false
      const { f } = fakeFetch({
        '/api/threads?ids=': url => {
          if (failing) throw new Error('busy')
          return page(decodeURIComponent(url.split('ids=')[1]!).split(','), null)
        },
        '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1'], '500'),
        '/api/threads?place=': () => {
          if (down) throw new Error('busy')
          return page(['t1'], '1000')
        },
      })
      await source.loadFromService(f)
      await source.loadMore('inbox', f)
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(f, () => es as unknown as EventSource)
      const mail = () => listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
      mail()
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(source.placeState('inbox')!.next).toBe('500')
      failing = down = true
      mail()
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(source.placeState('inbox')!.next).toBe('500')
      // The reload failed too: still to be done at the next.
      down = false
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(source.placeState('inbox')!.next).toBe('1000')
      stop()
    } finally {
      vi.restoreAllMocks()
      vi.useRealTimers()
    }
  })

  describe('what may have been missed is asked for again (#84)', () => {
    beforeEach(() => {
      vi.useFakeTimers()
      vi.spyOn(console, 'warn').mockImplementation(() => {})
    })
    afterEach(() => {
      vi.restoreAllMocks()
      vi.useRealTimers()
    })
    const stream = (f: typeof fetch) => {
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      const stop = source.connectEvents(f, () => es as unknown as EventSource)
      return { listeners, stop }
    }

    it('mail that came after the first pages and before the stream opened comes within a minute, and further down on scrolling', async () => {
      let inbox = ['t1']
      const { f, asked } = fakeFetch({
        '/api/threads?ids=': url => page(decodeURIComponent(url.split('ids=')[1]!).split(','), null),
        '/api/threads?place=inbox&limit=100&before=1000': () => page(['old1'], '500'),
        '/api/threads?place=': () => page(inbox, '1000'),
      })
      await source.loadFromService(f)
      await source.loadMore('inbox', f)
      inbox = ['between', 't1']
      const { listeners, stop } = stream(f)
      listeners.open!({})
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(store.threadById('between')).toBeDefined()
      expect(source.placeState('inbox')!.next).toBe('1000')
      // Once: nothing more came, so nothing more is asked.
      const before = asked.length
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER * 5)
      expect(asked.length).toBe(before)
      stop()
    })

    it('a reload that fails as the stream comes back is tried again, though no more mail comes', async () => {
      let down = false
      let inbox = ['t1']
      const { f, asked } = fakeFetch({
        '/api/threads?place=': () => {
          if (down) throw new Error('busy')
          return page(inbox, null)
        },
      })
      await source.loadFromService(f)
      const { listeners, stop } = stream(f)
      inbox = ['meanwhile', 't1']
      down = true
      listeners.error!({})
      listeners.open!({})
      await vi.advanceTimersByTimeAsync(0)
      down = false
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(store.threadById('meanwhile')).toBeDefined()
      // One that fails as Mail stops watching is not.
      down = true
      listeners.error!({})
      listeners.open!({})
      stop()
      await vi.advanceTimersByTimeAsync(0)
      const before = asked.length
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER * 2)
      expect(asked.length).toBe(before)
    })

    it('a changed thread whose fetch fails only after the minute’s reload began is asked for again', async () => {
      let refuse: (e: Error) => void = () => {}
      const { f: pages } = fakeFetch({ '/api/threads?place=': () => page(['t1'], '1000') })
      let inbox = 0
      const f = ((input: RequestInfo | URL) => {
        if (String(input).startsWith('/api/threads?ids=')) return new Promise<Response>((_, no) => (refuse = no))
        if (String(input).includes('place=inbox')) inbox++
        return pages(input)
      }) as typeof fetch
      await source.loadFromService(f)
      const { listeners, stop } = stream(f)
      listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t9'] }) })
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(inbox).toBe(2)
      refuse(new Error('busy'))
      await vi.advanceTimersByTimeAsync(source.RECOUNT_AFTER)
      expect(inbox).toBe(3)
      stop()
    })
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

  it("a body the service couldn't fetch isn't taken as loaded: the snippet stays, and it is asked for again", async () => {
    let fetched = false
    const { f } = fakeFetch({
      '/api/threads?place=': () => page(['t1'], null),
      '/api/threads/t1/bodies': () => ({ thread: 't1', messages: [{ id: 't1-m2', text: fetched ? 'All of it' : null, html: null, remoteImages: false, fetched }] }),
    })
    await source.loadFromService(f)
    await source.loadBodies('t1', f)
    const m2 = () => store.threadById('t1')!.messages.find(m => m.id === 't1-m2')!
    expect(m2().loaded).toBe(false)
    fetched = true
    await source.loadBodies('t1', f)
    expect(m2()).toMatchObject({ body: 'All of it', loaded: true })
  })

  it('a draft said to lack words while its body couldn’t be fetched isn’t once it has come whole (#438)', async () => {
    let fetched = false
    const { f } = fakeFetch({
      '/api/threads?place=': () => page(['t1'], null),
      // Its HTML lost from the disk, only its words are kept until it is fetched again.
      '/api/threads/t1/bodies': () => ({ thread: 't1', messages: [{ id: 't1-m2', text: 'All of it', html: fetched ? '<p>All of it</p>' : null, remoteImages: false, fetched, ...(fetched ? {} : { apart: true }) }] }),
    })
    await source.loadFromService(f)
    await source.loadBodies('t1', f)
    fetched = true
    await source.loadBodies('t1', f)
    const thread = store.threadById('t1')!
    const draft = draftFromElsewhere('t1-m2', { thread, message: thread.messages.find(m => m.id === 't1-m2')! })
    expect(draft).toMatchObject({ server: 't1-m2', html: '<p>All of it</p>' })
    expect(draft).not.toHaveProperty('apart')
  })

  it("a body that couldn't be fetched as its message was opened is shown once the service has it, the message still open", async () => {
    let fetched = false
    const { f, asked } = fakeFetch({
      '/api/threads?ids=': () => page(['t1'], null),
      '/api/threads?place=': () => page(['t1'], null),
      '/api/threads/t1/bodies': () => ({ thread: 't1', messages: ['t1-m1', 't1-m2'].map(id => ({ id, text: fetched ? 'All of it' : null, html: null, remoteImages: false, fetched })) }),
    })
    await source.loadFromService(f)
    const listeners: Record<string, (e: unknown) => void> = {}
    const stop = source.connectEvents(f, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }) as unknown as EventSource)
    await source.loadBodies('t1', f)
    fetched = true
    const content = () => listeners.threads!({ data: JSON.stringify({ kind: 'content', ids: ['t1'] }) })
    content()
    await vi.waitFor(() => expect(store.threadById('t1')!.messages.map(m => m.body)).toEqual(['All of it', 'All of it']))
    // Whole now: not asked for again.
    content()
    await vi.waitFor(() => expect(asked.filter(u => u.startsWith('/api/threads?ids='))).toHaveLength(2))
    expect(asked.filter(u => u.endsWith('/bodies'))).toHaveLength(2)
    stop()
  })

  it('mail from you: asked for by your addresses, as "from me" or by one of them (#133)', async () => {
    const sent = (id: string, email: string): HitJson => {
      const t = thread({ id })
      const from = { email, name: 'You' }
      return { thread: { ...t, messages: t.messages!.map(m => ({ ...m, from })) }, score: 1, messageId: `${id}-m1`, passage: null, from, at: null }
    }
    const { f, asked } = fakeFetch({
      '/api/threads?place=': () => ({ ...page([], null), me: 'me@example.org', mine: ['me@example.org', 'Work@example.org'] }),
      '/api/search': url => ({ hits: url.includes('me%40') || url.includes('q=kiwi') ? [sent('h1', 'me@example.org'), sent('h2', 'work@example.org')] : [sent('h2', 'work@example.org')] }),
    })
    await source.loadFromService(f)
    const { understand } = await import('./search')
    const search = async (q: string) => (await source.searchService(understand(q), undefined, f)).hits.map(h => h.thread.id)
    expect(await search('from me')).toEqual(['h1', 'h2'])
    expect(await search('from:work@example.org')).toEqual(['h2'])
    expect(asked.filter(u => u.startsWith('/api/search')).map(u => decodeURIComponent(u.split('&from=')[1]!))).toEqual(['me@example.org,work@example.org', 'work@example.org'])
    // With words too, and in the threads already here: from that address only.
    expect(await search('from:work@example.org kiwi')).toEqual(['h2'])
    const { search: here } = await import('./search')
    expect(here(store.allThreads(), understand('from:work@example.org')).map(h => h.thread.id)).toEqual(['h2'])
    expect(here(store.allThreads(), understand('from me')).length).toBe(2)
  })

  it('asks for the 100 addresses the service takes, however many senders a word names', async () => {
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [] }) })
    const ids = Array.from({ length: 900 }, (_, i) => `person${i}@example.org`)
    await source.searchService({ from: { label: 'Example', ids }, topic: [] }, undefined, f)
    expect(decodeURIComponent(asked[0]!.split('&from=')[1]!).split(',')).toEqual(ids.slice(0, 100))
  })

  it('searches every body on the service, narrowed here by what it does not filter', async () => {
    const hit = (id: string, over: Partial<ThreadJson> = {}): HitJson => ({
      thread: thread({ id, ...over }),
      score: 3,
      messageId: `${id}-m2`,
      passage: 'the *kiwi* plan',
      from: { email: 'ada@example.org', name: 'Ada' },
      at: '2026-12-15T09:00:00Z',
    })
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [hit('h1'), hit('h2', { unread: false }), hit('h3', { mailbox: 'spam' })] }) })
    const { hits: found } = await source.searchService({ topic: ['kiwi', 'plan'] }, undefined, f)
    expect(asked).toEqual(['/api/search?q=kiwi%20plan&limit=60'])
    expect(found.map(h => h.thread.id)).toEqual(['h1', 'h2'])
    expect(found[0]!.passage).toEqual({ text: 'the kiwi plan', from: 'ada@example.org', at: '2026-12-15T09:00:00Z' })
    // The threads found can be opened like any other.
    expect(store.threadById('h1')).toBeDefined()
    const { hits: unread } = await source.searchService({ topic: ['kiwi'], unread: true }, new Set(['h2']), f)
    expect(unread.map(h => h.thread.id)).toEqual(['h1', 'h2'])
    expect((await source.searchService({ topic: ['kiwi'], has: 'pdf' }, undefined, f)).hits.length).toBe(0)
  })

  it('a smart mailbox found again keeps the pages below and what was read there, not a row above that is no longer found', async () => {
    const { f } = fakeFetch({ '/api/search': () => ({ hits: ['f1', 'f2', 'f3', 'f4', 'f5', 'f6'].map(id => ({ thread: thread({ id, unread: id !== 'f1' }), score: 1, messageId: `${id}-m1`, passage: null, from: { email: 'ada@example.org', name: 'Ada' }, at: null })), next: null }) })
    const { hits } = await source.searchService({ topic: ['kiwi'] }, undefined, f)
    const pick = (...ns: number[]) => ns.map(n => hits[n - 1]!)
    const again = (had: number[], next: string | null, found: number[], more: string | null, keep: string[] = []) => {
      const page = source.foundAgain({ hits: pick(...had), next }, { hits: pick(...found), next: more }, new Set(keep))
      return [page.hits.map(h => h.thread.id).join(' '), page.next]
    }
    // Scrolled to f5: f3 is no longer found, f6 is new.
    expect(again([1, 2, 3, 4, 5], 'below 5', [6, 1, 2, 4], 'below 4')).toEqual(['f6 f1 f2 f4 f5', 'below 5'])
    // Its one page, all of it again.
    expect(again([1, 2], 'below 2', [1, 2], 'afresh')).toEqual(['f1 f2', 'afresh'])
    // All there is now, or none in both: what it had is let go of.
    expect(again([1, 2, 3], null, [1, 3], null)).toEqual(['f1 f3', null])
    expect(again([1, 2], 'below 2', [5, 6], 'below 6')).toEqual(['f5 f6', 'below 6'])
    // Read since in an unread one: it stays, and moves no page.
    expect(again([1, 2], null, [2], null, ['f1', 'f2'])).toEqual(['f2 f1', null])
    expect(again([2, 3, 1], null, [2, 3], 'below 3', ['f1'])).toEqual(['f2 f3 f1', 'below 3'])
    // A page of new mail down to f3, which a reply moved up: f1 and f2 are below it now, not gone, so it is paged afresh.
    const f3 = pick(3)[0]!
    const moved = { ...f3, thread: { ...f3.thread, messages: [...f3.thread.messages, { ...f3.thread.messages.at(-1)!, id: 'f3-m9' }] } }
    const afresh = source.foundAgain({ hits: pick(1, 2, 3, 4), next: 'below 4' }, { hits: [...pick(6), moved], next: 'below 3' }, new Set())
    expect([afresh.hits.map(h => h.thread.id).join(' '), afresh.next]).toEqual(['f6 f3', 'below 3'])
    // Gone from the mail here since.
    store.replaceThreads(store.allThreads().filter(t => t.id !== 'f5'))
    expect(again([1, 2, 4, 5, 6], 'below 6', [1, 2], 'below 2')).toEqual(['f1 f2 f4 f6', 'below 6'])
  })

  it('a search by sender alone asks the service for their mail', async () => {
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [] }) })
    await source.searchService({ from: { label: 'ada@example.org', ids: ['ada@example.org'] }, topic: [] }, undefined, f)
    expect(asked).toEqual(['/api/search?q=&limit=200&from=ada%40example.org'])
    await source.searchService({ from: { label: 'Ada', ids: ['ada@example.org'] }, topic: ['kiwi'] }, undefined, f)
    expect(asked[1]).toBe('/api/search?q=kiwi&limit=200&from=ada%40example.org')
    // More senders than it takes: with words, the first 100's mail would leave the others' out, so they narrow here.
    const ids = Array.from({ length: 101 }, (_, i) => `person${i}@example.org`)
    await source.searchService({ from: { label: 'Example', ids }, topic: ['kiwi'] }, undefined, f)
    expect(asked[2]).toBe('/api/search?q=kiwi&limit=200')
  })

  it('asks the service to narrow by all a search names, with words and without (#135)', async () => {
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [] }) })
    const june = { label: 'June', at: new Date('2026-06-01T00:00:00Z'), until: new Date('2026-07-01T00:00:00Z') }
    const ada = { label: 'ada@example.org', ids: ['ada@example.org'] }
    for (const topic of [[], ['kiwi']]) {
      await source.searchService({ topic, from: ada, since: june, unread: true, flagged: true, has: 'photo' }, undefined, f)
      const url = new URL(asked.at(-1)!, 'http://mail')
      expect(Object.fromEntries(url.searchParams)).toEqual({
        q: topic.join(' '), limit: '200', files: '1', from: 'ada@example.org', since: '2026-06-01T00:00:00.000Z', until: '2026-07-01T00:00:00.000Z', unread: '1', flagged: '1', kind: 'photo',
      })
    }
    await source.searchService({ topic: [], since: { label: 'Since June', at: june.at } }, undefined, f)
    expect(asked.at(-1)).toBe('/api/search?q=&limit=200&since=2026-06-01T00%3A00%3A00.000Z')
    await source.searchService({ topic: ['kiwi'], junk: true }, undefined, f)
    expect(asked.at(-1)).toMatch(/^\/api\/search\?q=kiwi&.*&junk=1$/)
    const nothing = { label: 'Someone', ids: ['p-1'] }
    expect([{ topic: ['kiwi'] }, { topic: [], unread: true }, { topic: [], flagged: true }, { topic: [], since: june }, { topic: [], has: 'pdf' as const }, { topic: [], from: ada }].map(source.asksService)).toEqual(Array(6).fill(true))
    expect([{ topic: [] }, { topic: [], from: nothing }, { topic: [], trash: true }, { topic: [], junk: true }].map(source.asksService)).toEqual([false, false, false, false])
  })

  it("a month a thing may be for goes with its names, and what the service finds from around then stays (#6)", async () => {
    const at = (id: string, when: string): HitJson => ({
      thread: thread({ id, messages: [{ ...thread({}).messages[0]!, id: `${id}-m`, at: when }] }), score: 1, messageId: `${id}-m`, passage: null, from: null, at: null,
    })
    const { f, asked } = fakeFetch({ '/api/search': () => ({ hits: [at('n1', '2026-07-03T09:00:00.000Z'), at('n2', '2026-06-10T09:00:00.000Z'), at('n3', '2025-07-03T09:00:00.000Z')] }) })
    const june = { label: 'June', at: new Date('2026-06-01T00:00:00Z'), until: new Date('2026-07-01T00:00:00Z') }
    const ids = async (since: object) => (await source.searchService({ topic: ['bill'], since: { ...june, ...since } }, undefined, f)).hits.map(h => h.thread.id)
    expect(await ids({ names: ['june', 'jun', '2026 06'] })).toEqual(['n1', 'n2'])
    expect(new URL(asked[0]!, 'http://mail').searchParams.get('names')).toBe('june,jun,2026 06')
    expect(await ids({})).toEqual(['n2'])
    expect(asked[1]).not.toContain('names')
  })

  it('an older service, which narrows by none of it: its hits are narrowed here, one message meeting the sender, the date and the kind', async () => {
    const message = (id: string, email: string, at: string, kind?: string) => ({
      ...thread({}).messages[0]!, id, at, from: { email, name: null },
      ...(kind ? { hasAttachments: true, attachments: [{ id: `${id}:a`, name: 'x', mimeType: '', size: 3, inline: false, local: true, kind }] } : {}),
    })
    const hit = (id: string, messages: ReturnType<typeof message>[], over: Partial<ThreadJson> = {}): HitJson => ({ thread: thread({ id, messages, ...over }), score: 1, messageId: messages[0]!.id, passage: null, from: null, at: null })
    const [ada, bo] = ['ada@example.org', 'bo@example.net']
    const hits = [
      hit('both', [message('m1', ada, '2026-06-10T09:00:00.000Z', 'pdf')]),
      hit('apart', [message('m2', ada, '2026-05-10T09:00:00.000Z', 'pdf'), message('m3', bo, '2026-06-10T09:00:00.000Z', 'pdf')]),
      hit('other kind', [message('m4', ada, '2026-06-10T09:00:00.000Z', 'photo')]),
      hit('read', [message('m5', ada, '2026-06-10T09:00:00.000Z', 'pdf')], { unread: false }),
    ]
    const { f } = fakeFetch({ '/api/search': () => ({ hits }) })
    const { hits: found } = await source.searchService({
      topic: ['kiwi'], unread: true, has: 'pdf', from: { label: ada!, ids: [ada!] }, since: { label: 'June', at: new Date('2026-06-01T00:00:00Z'), until: new Date('2026-07-01T00:00:00Z') },
    }, undefined, f)
    expect(found.map(h => h.thread.id)).toEqual(['both'])
  })
})

describe("the service's search, a page at a time (#285)", () => {
  let source: typeof import('./source')
  let store: typeof import('./store')
  beforeEach(async () => {
    vi.resetModules()
    source = await import('./source')
    store = await import('./store')
  })
  const hit = (id: string): HitJson => ({ thread: thread({ id }), score: 1, messageId: `${id}-m2`, passage: null, from: null, at: null })

  it('asks for the page after with the next the page before gave, and says when there are no more', async () => {
    const { f, asked } = fakeFetch({
      '/api/search?q=kiwi&limit=60&after=': () => ({ hits: [hit('p2'), hit('p3')], next: null }),
      '/api/search': () => ({ hits: [hit('p1')], next: '1800000000000:60' }),
    })
    const first = await source.searchService({ topic: ['kiwi'] }, undefined, f)
    expect(first.hits.map(h => h.thread.id)).toEqual(['p1'])
    expect(first.next).toBe('1800000000000:60')
    const second = await source.searchService({ topic: ['kiwi'] }, undefined, f, undefined, first.next)
    expect(asked).toEqual(['/api/search?q=kiwi&limit=60', '/api/search?q=kiwi&limit=60&after=1800000000000%3A60'])
    expect(second).toMatchObject({ next: null })
    expect(second.hits.map(h => h.thread.id)).toEqual(['p2', 'p3'])
    // An older service gives one page and no next: that page is all.
    const { f: older } = fakeFetch({ '/api/search': () => ({ hits: [hit('p1')] }) })
    expect((await source.searchService({ topic: ['kiwi'] }, undefined, older)).next).toBeNull()
  })

  it('a page asked for no more by the time it comes is dropped, its threads not taken', async () => {
    const abort = new AbortController()
    const f = (async () => {
      abort.abort()
      return Response.json({ hits: [hit('late')], next: null })
    }) as typeof fetch
    await expect(source.searchService({ topic: ['kiwi'] }, undefined, f, abort.signal)).rejects.toThrow('aborted')
    expect(store.threadById('late')).toBeUndefined()
  })

  it('pages put together hold each thread once, the first page\'s place kept', async () => {
    const { f } = fakeFetch({ '/api/search': () => ({ hits: [hit('a'), hit('b'), hit('c')] }) })
    const [a, b, c] = (await source.searchService({ topic: ['kiwi'] }, undefined, f)).hits
    expect(source.withNextPage([a!, b!], [b!, c!]).map(h => h.thread.id)).toEqual(['a', 'b', 'c'])
    expect(source.withNextPage([], [c!]).map(h => h.thread.id)).toEqual(['c'])
  })
})

describe("Media's own search on the service", () => {
  let source: typeof import('./source')
  let store: typeof import('./store')
  let mq: typeof import('./mediaQuery')
  beforeEach(async () => {
    vi.resetModules()
    source = await import('./source')
    store = await import('./store')
    mq = await import('./mediaQuery')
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
  const ids = (n: number, from = 0) => Array.from({ length: n }, (_, i) => `f${from + i}`)

  /**
   * A fetch of /api/media whose answers wait till `answer()`: what [reply] gives for the url, or an HTTP status.
   * An aborted request rejects, as the real fetch does.
   */
  const held = (reply: (url: string) => MediaJson | number) => {
    const open: { url: string; resolve: (r: Response) => void }[] = []
    const asked: string[] = []
    const aborted: string[] = []
    const f = ((input: RequestInfo | URL, init?: RequestInit) =>
      new Promise<Response>((resolve, reject) => {
        const url = String(input)
        asked.push(url)
        const req = { url, resolve }
        open.push(req)
        init?.signal?.addEventListener('abort', () => {
          open.splice(open.indexOf(req), 1)
          aborted.push(url)
          reject(new DOMException('aborted', 'AbortError'))
        })
      })) as typeof fetch
    /** Answers the oldest request still open, and lets the controller go on. */
    const answer = async () => {
      const r = open.shift()!
      const a = reply(r.url)
      r.resolve(typeof a === 'number' ? new Response('{}', { status: a }) : new Response(JSON.stringify(a), { status: 200 }))
      await vi.advanceTimersByTimeAsync(0)
    }
    const all = async () => {
      while (open.length) await answer()
    }
    return { f, asked, aborted, open, answer, all }
  }
  const waitTyping = () => vi.advanceTimersByTimeAsync(mq.MEDIA_WAIT)

  beforeEach(() => {
    vi.useFakeTimers()
    vi.spyOn(console, 'warn').mockImplementation(() => {})
  })
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('asks a moment after typing stops, then the next page as the grid scrolls, once at a time', async () => {
    const s = held(url => (url.includes('before=c1') ? media(['f3', 'f2'], null) : media(['f1', 'f2'], 'c1')))
    const q = mq.createMediaQuery(s.f)
    const told = vi.fn()
    q.subscribe(told)
    q.set('document', 'lea')
    await vi.advanceTimersByTimeAsync(100)
    q.set('document', '  lease deed ')
    await vi.advanceTimersByTimeAsync(mq.MEDIA_WAIT - 1)
    expect(s.asked).toEqual([])
    await vi.advanceTimersByTimeAsync(1)
    expect(s.asked).toEqual(['/api/media?kind=document&q=lease%20deed&limit=60'])
    await s.answer()
    expect(q.found()).toEqual({ kind: 'document', query: 'lease deed', ids: ['f1', 'f2'], next: 'c1', short: true })
    expect(told).toHaveBeenCalled()
    // The threads found can be opened like any other, each file on its message.
    expect(store.threadById('t-f1')!.messages[1]!.attachments!.map(a => a.id)).toEqual(['f1'])
    // Two files where 60 were asked for, not the end: a short page, its next asked for unscrolled.
    expect(s.asked.at(-1)).toBe('/api/media?kind=document&q=lease%20deed&limit=60&before=c1')
    q.scrolledToEnd()
    expect(s.asked.length).toBe(2)
    await s.answer()
    // Each file once, in the service's order.
    expect(q.found()).toMatchObject({ ids: ['f1', 'f2', 'f3'], next: null })
    // The end: nothing more to ask for. The same kind and words again: nothing either.
    q.scrolledToEnd()
    q.set('document', 'lease deed')
    await waitTyping()
    expect(s.asked.length).toBe(2)
  })

  it('words changed while asking: the old request is aborted and its answer dropped', async () => {
    const s = held(url => (url.includes('q=falls') ? media(['new1'], null) : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    q.set('all', 'falls')
    expect(s.aborted).toEqual(['/api/media?kind=photo&q=&limit=60'])
    expect(q.found()).toBeNull()
    await waitTyping()
    await s.all()
    expect(q.found()).toMatchObject({ kind: 'all', query: 'falls', ids: ['new1'] })
    expect(store.threadById('t-f0')).toBeUndefined()
  })

  it('a page asked for by scrolling is dropped when the words change before it comes', async () => {
    const s = held(url => (url.includes('q=x') ? media(['x1'], null) : url.includes('before=') ? media(ids(60, 60), null) : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    q.scrolledToEnd()
    expect(s.open.length).toBe(1)
    q.set('photo', 'x')
    await waitTyping()
    await s.all()
    expect(q.found()).toMatchObject({ query: 'x', ids: ['x1'] })
  })

  it('new mail while asking is asked for once it answers, once however much came', async () => {
    const s = held(() => media(ids(60), 'c1'))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    // Mail seen while typing: the first answer has it already.
    q.mailSeen()
    await waitTyping()
    await s.answer()
    expect(s.asked.length).toBe(1)
    // Mail with nothing asking: asked at once; a burst while that asks, once after it.
    q.mailSeen()
    for (let i = 0; i < 20; i++) q.mailSeen()
    expect(s.asked.length).toBe(2)
    await s.answer()
    expect(s.asked.length).toBe(3)
    await s.answer()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(s.asked.length).toBe(3)
    expect(s.open.length).toBe(0)
  })

  it("the stream's new mail reaches each window's narrowed Media, a burst at most every MAIL_SEEN_EVERY", async () => {
    const { f, asked } = fakeFetch({
      '/api/threads?ids=': url => page(decodeURIComponent(url.split('ids=')[1]!).split(','), null),
      '/api/threads?place=': () => page(['t1'], null),
      '/api/media': () => media(ids(60), 'c1'),
    })
    vi.stubGlobal('fetch', f)
    try {
      await source.loadFromService(f)
      const listeners: Record<string, (e: unknown) => void> = {}
      const es = { addEventListener: (k: string, l: (e: unknown) => void) => (listeners[k] = l), close: vi.fn() }
      source.connectEvents(f, () => es as unknown as EventSource)
      // Two Mail windows in one renderer, each its own: the other leaving Media doesn't stop this one.
      const narrowed = mq.createMediaQuery(f)
      const other = mq.createMediaQuery(f)
      const stops = [mq.followMail(narrowed), mq.followMail(other)]
      narrowed.set('photo', '')
      other.set('document', 'x')
      other.close()
      await waitTyping()
      expect(narrowed.found()?.ids.length).toBe(60)
      const before = asked.filter(u => u.startsWith('/api/media')).length
      for (let i = 0; i < 30; i++) {
        listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: [`t${i}`] }) })
        await vi.advanceTimersByTimeAsync(100)
      }
      await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
      const refreshes = asked.filter(u => u.startsWith('/api/media')).length - before
      // 3 s of mail: the first at once, then one each MAIL_SEEN_EVERY, the last of the burst not lost.
      expect(refreshes).toBeGreaterThanOrEqual(2)
      expect(refreshes).toBeLessThanOrEqual(1 + Math.ceil(3000 / source.MAIL_SEEN_EVERY))
      narrowed.close()
      for (const stop of stops) stop()
      // Stopped: no more mail is told to it.
      narrowed.set('photo', 'y')
      await waitTyping()
      const after = asked.length
      listeners.threads!({ data: JSON.stringify({ kind: 'mail', ids: ['t99'] }) })
      await vi.advanceTimersByTimeAsync(source.MAIL_SEEN_EVERY)
      expect(asked.filter(u => u.startsWith('/api/media')).length).toBe(asked.slice(0, after).filter(u => u.startsWith('/api/media')).length)
      narrowed.close()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('short pages are followed to the end, stopping when the words change or Media is left', async () => {
    const s = held(url => {
      const at = Number(/before=c(\d+)/.exec(url)?.[1] ?? 0)
      return at < 5 ? media([], `c${at + 1}`) : media(['last'], null)
    })
    const q = mq.createMediaQuery(s.f)
    q.set('document', 'rare')
    await waitTyping()
    await s.all()
    expect(s.asked.length).toBe(6)
    expect(q.found()).toMatchObject({ ids: ['last'], next: null })

    const t = held(url => media([], `c${Number(/before=c(\d+)/.exec(url)?.[1] ?? 0) + 1}`))
    const r = mq.createMediaQuery(t.f)
    r.set('document', 'rarer')
    await waitTyping()
    await t.answer()
    await t.answer()
    expect(t.asked.length).toBe(3)
    r.close()
    expect(t.aborted.length).toBe(1)
    await vi.advanceTimersByTimeAsync(10_000)
    r.mailSeen()
    r.scrolledToEnd()
    expect(t.asked.length).toBe(3)
    expect(r.found()).toBeNull()
  })

  it('a page past the first that comes back short before the end is followed at once', async () => {
    const s = held(url => (url.includes('before=c2') ? media(ids(60, 60), 'c3') : url.includes('before=c1') ? media([], 'c2') : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    expect(s.open.length).toBe(0)
    q.scrolledToEnd()
    await s.answer()
    expect(s.asked.at(-1)).toContain('before=c2')
    await s.answer()
    expect(q.found()).toMatchObject({ next: 'c3', short: false })
    expect(q.found()!.ids.length).toBe(120)
    expect(s.open.length).toBe(0)
  })

  it('asked again as new mail comes, it keeps as many files as were scrolled to (up to 200)', async () => {
    const s = held(url =>
      url.includes('before=c1') ? media(ids(10, 60), null) : url.includes('limit=70') ? media(['new', ...ids(69)], 'c3') : media(ids(60), 'c1'),
    )
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    q.scrolledToEnd()
    await s.answer()
    expect(q.found()!.ids.length).toBe(70)
    q.mailSeen()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=70')
    await s.answer()
    expect(q.found()).toMatchObject({ ids: ['new', ...ids(69)], next: 'c3' })
    // Other words start again from a page.
    q.set('photo', 'x')
    await waitTyping()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=x&limit=60')
  })

  it('asked again past the 200 files a page holds, the files below it stay, and scrolling on neither repeats nor skips', async () => {
    const s = held(url => {
      const at = Number(/before=c(\d+)/.exec(url)?.[1] ?? 0)
      if (url.includes('limit=200')) return media(['new', ...ids(199)], 'c9')
      return media(ids(60, at * 60), `c${at + 1}`)
    })
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    for (let i = 0; i < 4; i++) {
      q.scrolledToEnd()
      await s.answer()
    }
    expect(q.found()!.ids).toEqual(ids(300))
    q.mailSeen()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=200')
    await s.answer()
    expect(q.found()).toMatchObject({ ids: ['new', ...ids(300)], next: 'c5', short: false })
    q.scrolledToEnd()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=60&before=c5')
    await s.answer()
    expect(q.found()!.ids).toEqual(['new', ...ids(360)])
  })

  it('scrolled to the end while asked again for mail: the next page once that answers', async () => {
    const s = held(url => (url.includes('before=c1') ? media(ids(60, 60), null) : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    q.mailSeen()
    q.scrolledToEnd()
    expect(s.asked.length).toBe(2)
    await s.answer()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=60&before=c1')
    await s.answer()
    expect(q.found()!.ids).toEqual(ids(120))
  })

  it('scrolled to the end while asked again for mail, with more mail meanwhile: the next page after the refreshes, not lost', async () => {
    const s = held(url => (url.includes('before=c1') ? media(ids(60, 60), null) : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    q.mailSeen()
    q.scrolledToEnd()
    q.mailSeen()
    await s.answer()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=60')
    await s.answer()
    expect(s.asked.at(-1)).toBe('/api/media?kind=photo&q=&limit=60&before=c1')
    await s.answer()
    expect(q.found()!.ids).toEqual(ids(120))
  })

  it('scrolling on while the next page is asked for asks for that page only, not one more after it', async () => {
    const s = held(url => media(ids(60, Number(/before=c(\d+)/.exec(url)?.[1] ?? 0) * 60), `c${Number(/before=c(\d+)/.exec(url)?.[1] ?? 0) + 1}`))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', '')
    await waitTyping()
    await s.answer()
    for (let i = 0; i < 5; i++) q.scrolledToEnd()
    expect(s.asked.length).toBe(2)
    await s.answer()
    expect(s.asked.length).toBe(2)
    expect(q.found()!.ids).toEqual(ids(120))
  })

  it('a failure is not asked again in a loop: the next mail, or a scroll, asks again', async () => {
    let failing = true
    const s = held(url => (failing ? 500 : url.includes('before=') ? media(ids(60, 60), null) : media(ids(60), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('file', '')
    await waitTyping()
    // The first answer fails: nothing shows, nothing is asked till mail comes.
    await s.answer()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(s.asked.length).toBe(1)
    expect(q.found()).toBeNull()
    failing = false
    q.mailSeen()
    await s.answer()
    expect(q.found()!.ids.length).toBe(60)
    // A refresh that fails leaves what was found; the next mail asks again.
    failing = true
    q.mailSeen()
    q.mailSeen()
    await s.answer()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(s.asked.length).toBe(3)
    expect(q.found()!.ids.length).toBe(60)
    // A page that fails leaves what was found; scrolling asks again.
    q.scrolledToEnd()
    await s.answer()
    expect(q.found()).toMatchObject({ next: 'c1' })
    failing = false
    q.scrolledToEnd()
    await s.answer()
    expect(q.found()).toMatchObject({ next: null })
    expect(q.found()!.ids.length).toBe(120)
  })

  it('a short page whose next fails: the next mail follows it on, then asks for the mail', async () => {
    let failing = false
    const s = held(url => (failing ? 500 : url.includes('before=c1') ? media(ids(60, 3), null) : media(ids(3), 'c1')))
    const q = mq.createMediaQuery(s.f)
    q.set('file', 'x')
    await waitTyping()
    await s.answer()
    failing = true
    await s.answer()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(s.asked.length).toBe(2)
    failing = false
    q.mailSeen()
    expect(s.asked.at(-1)).toContain('before=c1')
    await s.answer()
    expect(q.found()!.ids.length).toBe(63)
    // Then the mail: asked again for as many as were found.
    expect(s.asked.at(-1)).toBe('/api/media?kind=file&q=x&limit=63')
  })

  it('left: nothing more is asked, an answer that comes after changes nothing, and coming back shows the last answer', async () => {
    const s = held(() => media(ids(60), 'c1'))
    const q = mq.createMediaQuery(s.f)
    q.set('photo', 'cat')
    await waitTyping()
    await s.answer()
    const found = q.found()
    q.mailSeen()
    q.close()
    expect(s.aborted.length).toBe(1)
    expect(q.found()).toBeNull()
    q.mailSeen()
    q.scrolledToEnd()
    await vi.advanceTimersByTimeAsync(10_000)
    expect(s.asked.length).toBe(2)
    // Left before the first answer: its threads don't join the store either.
    q.set('photo', 'dog')
    await waitTyping()
    const late = s.open.length
    q.close()
    expect(late).toBe(1)
    q.set('photo', 'cat')
    expect(q.found()).toBe(found)
  })

  it('an answer that comes in after its request was aborted changes nothing', async () => {
    const { f } = fakeFetch({ '/api/media': () => media(['x'], null) })
    const abort = new AbortController()
    const asked = source.mediaPage(f, source.mediaUrl('photo', 'x'), abort.signal)
    abort.abort()
    await expect(asked).rejects.toThrow()
    expect(store.threadById('t-x')).toBeUndefined()
  })

  it('mediaShort: a page cut short by how much the service reads, not by the end', () => {
    const found = (n: number, next: string | null, short = false) => ({ kind: 'photo' as const, query: '', ids: ids(n), next, short })
    expect(mq.mediaShort(found(0, 'c1'))).toBe(true)
    expect(mq.mediaShort(found(59, 'c1'))).toBe(true)
    expect(mq.mediaShort(found(60, 'c1'))).toBe(false)
    expect(mq.mediaShort(found(3, null))).toBe(false)
    expect(mq.mediaShort(null)).toBe(false)
    // A later page that came back short (scrolled to, at the grid's end): no scroll is left to ask for the next.
    expect(mq.mediaShort(found(70, 'c1', true))).toBe(true)
  })

  describe('every state × event (the table atop mediaQuery.ts)', () => {
    type Next = 'fail' | 'short' | 'end' | null
    /**
     * A service with endless pages: a first page holds as many as asked (its next after them), a later one 60. The
     * answer after `once(...)` is instead a failure, a short page (not the end), or the end.
     */
    const service = () => {
      let next: Next = null
      const s = held(url => {
        const take = next
        next = null
        if (take === 'fail') return 500
        const at = /before=c(\d+)/.exec(url)
        const limit = Number(/limit=(\d+)/.exec(url)![1])
        const from = at ? Number(at[1]) * 60 : 0
        const n = take === 'short' ? (at ? 5 : 3) : take === 'end' ? 10 : at ? 60 : limit
        const cursor = at ? Number(at[1]) + 1 : Math.max(1, Math.ceil(limit / 60))
        return media(ids(n, from), take === 'end' ? null : `c${cursor}`)
      })
      return { ...s, once: (n: Next) => void (next = n) }
    }
    type S = ReturnType<typeof service>
    type Q = ReturnType<typeof mq.createMediaQuery>
    const A = () => ['photo', 'a'] as const
    const start = async (q: Q, s: S, n: Next = null) => {
      q.set(...A())
      await waitTyping()
      s.once(n)
      await s.answer()
    }
    const states: Record<string, (q: Q, s: S) => Promise<void>> = {
      'no target (left after an answer)': async (q, s) => {
        await start(q, s)
        q.close()
      },
      waiting: async q => q.set(...A()),
      'waiting, last answer shown': async (q, s) => {
        await start(q, s)
        q.close()
        q.set(...A())
      },
      'waiting, last answer shown, at its end': async (q, s) => {
        await start(q, s, 'end')
        q.close()
        q.set(...A())
      },
      'asking first': async q => {
        q.set(...A())
        await waitTyping()
      },
      idle: (q, s) => start(q, s),
      'idle, at the end': (q, s) => start(q, s, 'end'),
      'idle, first failed': (q, s) => start(q, s, 'fail'),
      'idle, short page whose next failed': async (q, s) => {
        await start(q, s, 'short')
        s.once('fail')
        await s.answer()
      },
      'asking refresh': async (q, s) => {
        await start(q, s)
        q.mailSeen()
      },
      'asking refresh, at the end': async (q, s) => {
        await start(q, s, 'end')
        q.mailSeen()
      },
      'asking more': async (q, s) => {
        await start(q, s)
        q.scrolledToEnd()
      },
      'asking follow': (q, s) => start(q, s, 'short'),
    }
    const events: Record<string, (q: Q, s: S) => void> = {
      'set same': q => q.set(...A()),
      'set other': q => q.set('photo', 'b'),
      close: q => q.close(),
      mailSeen: q => q.mailSeen(),
      scrolledToEnd: q => q.scrolledToEnd(),
      'answer ok': () => {},
      'answer short': (_, s) => s.once('short'),
      'answer failed': (_, s) => s.once('fail'),
    }
    // [state, event, asked from the event on ("a60": words a, limit 60; "a>c1": the page after c1), aborted, found ("a120": words a, 120 files)]
    const cells: [string, string, string[], number, string | null][] = [
      ['no target (left after an answer)', 'set same', ['a60'], 0, 'a60'],
      ['no target (left after an answer)', 'set other', ['b60'], 0, 'b60'],
      ['no target (left after an answer)', 'close', [], 0, null],
      ['no target (left after an answer)', 'mailSeen', [], 0, null],
      ['no target (left after an answer)', 'scrolledToEnd', [], 0, null],
      ['waiting', 'set same', ['a60'], 0, 'a60'],
      ['waiting', 'set other', ['b60'], 0, 'b60'],
      ['waiting', 'close', [], 0, null],
      ['waiting', 'mailSeen', ['a60'], 0, 'a60'],
      ['waiting', 'scrolledToEnd', ['a60'], 0, 'a60'],
      ['waiting, last answer shown', 'set same', ['a60'], 0, 'a60'],
      ['waiting, last answer shown', 'set other', ['b60'], 0, 'b60'],
      ['waiting, last answer shown', 'close', [], 0, null],
      ['waiting, last answer shown', 'mailSeen', ['a60'], 0, 'a60'],
      ['waiting, last answer shown', 'scrolledToEnd', ['a60', 'a>c1'], 0, 'a120'],
      ['waiting, last answer shown, at its end', 'scrolledToEnd', ['a60', 'a>c1'], 0, 'a120'],
      ['asking first', 'set same', [], 0, 'a60'],
      ['asking first', 'set other', ['b60'], 1, 'b60'],
      ['asking first', 'close', [], 1, null],
      ['asking first', 'mailSeen', ['a60'], 0, 'a60'],
      ['asking first', 'scrolledToEnd', [], 0, 'a60'],
      ['asking first', 'answer ok', [], 0, 'a60'],
      ['asking first', 'answer short', ['a>c1'], 0, 'a63'],
      ['asking first', 'answer failed', [], 0, null],
      ['idle', 'set same', [], 0, 'a60'],
      ['idle', 'set other', ['b60'], 0, 'b60'],
      ['idle', 'close', [], 0, null],
      ['idle', 'mailSeen', ['a60'], 0, 'a60'],
      ['idle', 'scrolledToEnd', ['a>c1'], 0, 'a120'],
      ['idle, at the end', 'set same', [], 0, 'a10'],
      ['idle, at the end', 'set other', ['b60'], 0, 'b60'],
      ['idle, at the end', 'close', [], 0, null],
      ['idle, at the end', 'mailSeen', ['a60'], 0, 'a60'],
      ['idle, at the end', 'scrolledToEnd', [], 0, 'a10'],
      ['idle, first failed', 'set same', [], 0, null],
      ['idle, first failed', 'set other', ['b60'], 0, 'b60'],
      ['idle, first failed', 'close', [], 0, null],
      ['idle, first failed', 'mailSeen', ['a60'], 0, 'a60'],
      ['idle, first failed', 'scrolledToEnd', [], 0, null],
      ['idle, short page whose next failed', 'set same', [], 0, 'a3'],
      ['idle, short page whose next failed', 'set other', ['b60'], 0, 'b60'],
      ['idle, short page whose next failed', 'close', [], 0, null],
      ['idle, short page whose next failed', 'mailSeen', ['a>c1', 'a63'], 0, 'a63'],
      ['idle, short page whose next failed', 'scrolledToEnd', ['a>c1'], 0, 'a63'],
      ['asking refresh', 'set same', [], 0, 'a60'],
      ['asking refresh', 'set other', ['b60'], 1, 'b60'],
      ['asking refresh', 'close', [], 1, null],
      ['asking refresh', 'mailSeen', ['a60'], 0, 'a60'],
      ['asking refresh', 'scrolledToEnd', ['a>c1'], 0, 'a120'],
      ['asking refresh', 'answer ok', [], 0, 'a60'],
      ['asking refresh', 'answer short', ['a>c1'], 0, 'a63'],
      ['asking refresh', 'answer failed', [], 0, 'a60'],
      ['asking refresh, at the end', 'scrolledToEnd', ['a>c1'], 0, 'a120'],
      ['asking more', 'set same', [], 0, 'a120'],
      ['asking more', 'set other', ['b60'], 1, 'b60'],
      ['asking more', 'close', [], 1, null],
      ['asking more', 'mailSeen', ['a120'], 0, 'a120'],
      ['asking more', 'scrolledToEnd', [], 0, 'a120'],
      ['asking more', 'answer ok', [], 0, 'a120'],
      ['asking more', 'answer short', ['a>c2'], 0, 'a125'],
      ['asking more', 'answer failed', [], 0, 'a60'],
      ['asking follow', 'set same', [], 0, 'a63'],
      ['asking follow', 'set other', ['b60'], 1, 'b60'],
      ['asking follow', 'close', [], 1, null],
      ['asking follow', 'mailSeen', ['a63'], 0, 'a63'],
      ['asking follow', 'scrolledToEnd', [], 0, 'a63'],
      ['asking follow', 'answer ok', [], 0, 'a63'],
      ['asking follow', 'answer short', ['a>c2'], 0, 'a68'],
      ['asking follow', 'answer failed', [], 0, 'a3'],
    ]
    const url = (code: string) => {
      const [, q, limit, before] = /^([ab])(?:(\d+)|>(c\d+))$/.exec(code)!
      return before ? `/api/media?kind=photo&q=${q}&limit=60&before=${before}` : `/api/media?kind=photo&q=${q}&limit=${limit}`
    }

    it.each(cells)('%s, %s', async (state, event, asked, aborted, found) => {
      const s = service()
      const q = mq.createMediaQuery(s.f)
      await states[state]!(q, s)
      const from = s.asked.length
      const abortedFrom = s.aborted.length
      events[event]!(q, s)
      expect(s.aborted.length - abortedFrom).toBe(aborted)
      // Answered as they come, one at a time, till nothing more is asked.
      for (let i = 0; ; i++) {
        expect(i).toBeLessThan(10)
        expect(s.open.length).toBeLessThanOrEqual(1)
        await vi.advanceTimersByTimeAsync(10_000)
        if (!s.open.length) break
        await s.answer()
      }
      expect(s.asked.slice(from)).toEqual(asked.map(url))
      const f = q.found()
      expect(f && `${f.query}${f.ids.length}`).toBe(found)
    })
  })

})

describe('mail seen, told to a narrowed Media', () => {
  let source: typeof import('./source')
  beforeEach(async () => {
    vi.resetModules()
    source = await import('./source')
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

  it('names the step a change is of, and to take one back names it alone', async () => {
    const { sendChanges } = await import('./source')
    const bodies: unknown[] = []
    const f = (async (_: RequestInfo | URL, init?: RequestInit) => {
      bodies.push(JSON.parse(String(init!.body)))
      return Response.json({ failed: [] })
    }) as typeof fetch
    await sendChanges(['t1'], { mailbox: 'archive' }, f, { id: 's1' })
    await sendChanges(['t1'], { mailbox: 'inbox' }, f, { id: 's1', undo: true })
    expect(bodies).toEqual([{ threads: ['t1'], mailbox: 'archive', step: 's1' }, { threads: ['t1'], undo: 's1' }])
    // Fewer at a time: it is a call or two for each message.
    bodies.length = 0
    await sendChanges(['t1', 't2', 't3', 't4', 't5', 't6'], {}, f, { id: 's1', undo: true })
    expect(bodies).toEqual([{ threads: ['t1', 't2', 't3', 't4', 't5'], undo: 's1' }, { threads: ['t6'], undo: 's1' }])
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

describe('the first message of a conversation', () => {
  it('is the one the service marks, as it would refuse to move it', () => {
    const m = thread({}).messages[0]!
    const t = thread({ messages: [{ ...m, first: true }, { ...m, id: 'x2', first: false }, { ...m, id: 'x3' }] })
    const { threads } = toThreads([{ me: 'me@example.com', threads: [t], next: null }])
    expect(threads[0]!.messages.map(x => x.first)).toEqual([true, false, undefined])
  })

  it('list pages leave the mark out: an opened conversation without it loads its threads again, once at a time', async () => {
    const { loadStarts } = await import('./source')
    const asked: string[] = []
    let answer: () => void = () => {}
    const f = ((url: RequestInfo | URL) => {
      asked.push(String(url))
      return new Promise<Response>(resolve => {
        answer = () => resolve(new Response(JSON.stringify({ me: 'me@example.com', threads: [], next: null, missing: [] }), { status: 200 }))
      })
    }) as typeof fetch
    const first = loadStarts(['t1', 't2'], f)
    void loadStarts(['t1', 't2'], f)
    answer()
    await first
    expect(asked).toEqual(['/api/threads?ids=t1,t2'])
  })
})

describe('a draft made elsewhere, opened', () => {
  it('names the message it answers as the service holds it now: come, or moved on its server, since the draft was listed', async () => {
    const { loadDraft } = await import('./source')
    const { mergeThreads, threadById } = await import('./store')
    const d = { ...thread({}).messages[0]!, id: 'm-reply', draft: true }
    const listed = thread({ id: 't-reply', messages: [{ ...d, answers: { id: 'old', thread: 't-old' } }] })
    const now = { ...listed, messages: [{ ...d, answers: { id: 'new', thread: 't-new' } }] }
    const page = (t: typeof listed) => ({ me: 'me@example.com', threads: [t], next: null, missing: [] })
    mergeThreads(toThreads([page(listed)]).threads)
    const asked: string[] = []
    let down = false
    const f = (async (url: RequestInfo | URL) => {
      asked.push(String(url))
      if (down) throw new TypeError('Failed to fetch')
      return new Response(JSON.stringify(String(url).endsWith('/bodies') ? { messages: [{ id: 'm-reply', text: 'Yes', html: null, fetched: true, remoteImages: false }] } : page(now)), { status: 200 })
    }) as typeof fetch
    await loadDraft('t-reply', f)
    // Asked again once read, as only then does the service know its files (below).
    expect(asked).toEqual(['/api/threads?ids=t-reply', '/api/threads/t-reply/bodies', '/api/threads?ids=t-reply'])
    const held = () => threadById('t-reply')!.messages[0]!
    expect(held()).toMatchObject({ body: 'Yes', loaded: true, written: { answers: { id: 'new', thread: 't-new' } } })
    // The service away: opened as it is here.
    down = true
    expect(await loadDraft('t-reply', f)).toBe(true)
    expect(held()).toMatchObject({ body: 'Yes', loaded: true })
    mergeThreads([], ['t-reply'])
  })

  it('shows the files the service found as it read it just now; and says so when they can’t be known (#157)', async () => {
    const { loadDraft } = await import('./source')
    const { mergeThreads, threadById } = await import('./store')
    const d = { ...thread({}).messages[0]!, id: 'm-files', draft: true }
    const page = (read: boolean) => ({ me: 'me@example.com', threads: [thread({ id: 't-files', messages: [read ? { ...d, attachments: [{ id: 'a:1', name: 'plan.pdf', mimeType: 'application/pdf', size: 2048, inline: false, local: false }] } : d] })], next: null, missing: [] })
    let read = false
    let downOnceRead = true
    const f = (async (url: RequestInfo | URL) => {
      if (String(url).endsWith('/bodies')) {
        read = true
        return Response.json({ messages: [{ id: 'm-files', text: 'Yes', html: null, fetched: true, remoteImages: false }] })
      }
      if (read && downOnceRead) throw new TypeError('Failed to fetch')
      return Response.json(page(read))
    }) as typeof fetch
    const held = () => threadById('t-files')!.messages[0]!
    mergeThreads(toThreads([page(false)]).threads)
    expect(await loadDraft('t-files', f)).toBe(false)
    expect(held().attachments).toBeUndefined()
    // Again, the service still away: read already, but its files still not known.
    expect(await loadDraft('t-files', f)).toBe(false)
    downOnceRead = false
    // Tried again: told again by the service, which knows them now.
    expect(await loadDraft('t-files', f)).toBe(true)
    expect(held()).toMatchObject({ loaded: true, attachments: [{ id: 'a:1', name: 'plan.pdf' }] })
    mergeThreads([], ['t-files'])
  })
})

describe('sender pictures', () => {
  it('a message names its sender\'s picture by the service\'s URL, only for a hash the service could have made', () => {
    const hash = 'a'.repeat(64)
    const m = thread({}).messages[0]!
    const t = thread({ messages: [{ ...m, picture: hash }, { ...m, id: 'x2', picture: '../../api/send' }, { ...m, id: 'x3', picture: null }] })
    const { threads } = toThreads([{ me: 'me@example.com', threads: [t], next: null }])
    expect(threads[0]!.messages.map(x => x.picture)).toEqual([`/api/pictures/${hash}`, undefined, undefined])
  })

  it('and its photo from the address books (#481), the same way, beside its logo', () => {
    const [photo, logo] = ['b'.repeat(64), 'c'.repeat(64)]
    const m = thread({}).messages[0]!
    const t = thread({ messages: [{ ...m, photo, picture: logo }, { ...m, id: 'x2', photo: 'javascript:alert(1)' }, { ...m, id: 'x3', photo: null }] })
    const { threads } = toThreads([{ me: 'me@example.com', threads: [t], next: null }])
    expect(threads[0]!.messages.map(x => [x.photo, x.picture])).toEqual([[`/api/pictures/${photo}`, `/api/pictures/${logo}`], [undefined, undefined], [undefined, undefined]])
  })

  it('a domain\'s icon is marked as one, so it isn\'t drawn as a logo or a person', () => {
    const hash = 'a'.repeat(64)
    const m = thread({}).messages[0]!
    const { threads } = toThreads([{ me: 'me@example.com', threads: [thread({ messages: [{ ...m, picture: hash, icon: true }, { ...m, id: 'x2', picture: hash }] })], next: null }])
    expect(threads[0]!.messages.map(x => isDomainIcon(x.picture!))).toEqual([true, false])
  })
})

describe('Move to a new conversation through the service', () => {
  it('posts the message, then loads the threads it changed; Undo posts the split', async () => {
    const { splitConversation, rejoinConversation } = await import('./source')
    const asked: string[] = []
    const f = (async (url: RequestInfo | URL, init?: RequestInit) => {
      asked.push(`${init?.method ?? 'GET'} ${String(url)}${init?.body ? ` ${String(init.body)}` : ''}`)
      if (String(url) === '/api/conversations/split') return new Response(JSON.stringify({ split: 's1', threads: ['t1', 't1:s:m2'] }), { status: 200 })
      if (String(url) === '/api/conversations/rejoin') return new Response(JSON.stringify({ threads: ['t1'] }), { status: 200 })
      return new Response(JSON.stringify({ me: 'me@example.com', threads: [], next: null, missing: [] }), { status: 200 })
    }) as typeof fetch
    expect(await splitConversation('m2', f)).toEqual({ split: 's1' })
    expect(await rejoinConversation('s1', f)).toBeNull()
    expect(asked).toEqual([
      'POST /api/conversations/split {"message":"m2"}',
      'GET /api/threads?ids=t1,t1%3As%3Am2',
      'POST /api/conversations/rejoin {"split":"s1"}',
      'GET /api/threads?ids=t1',
    ])
  })

  it('says why, in the service\'s words, when it is refused', async () => {
    const { splitConversation } = await import('./source')
    const f = (async () => new Response(JSON.stringify({ error: 'It is the only message in its conversation.' }), { status: 409 })) as typeof fetch
    expect(await splitConversation('m1', f)).toEqual({ error: 'It is the only message in its conversation.' })
    const down = (async () => {
      throw new TypeError('fetch failed')
    }) as typeof fetch
    expect(await splitConversation('m1', down)).toEqual({ error: 'Mail couldn’t reach its service.' })
  })
})
