// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'

/* Mail opens where it was left (#74): the app's own window, on real mail's path, against a made-up service. */

const KEY = 'mail.whereLeft'
const ADA = 'ada@example.org'
const BOB = 'bob@example.org'
type Made = { id: string; place: string; minute: number; unread?: boolean; account?: string; conversation?: string }

describe('Mail opens where it was left', () => {
  let mail: Made[]
  let accounts: string[]
  let asked: string[]
  let pageSize: number
  /** The furthest down a first page reaches for a message (`through`); null: a service from before it. */
  let most: number | null
  /** Requests whose address starts so wait until let go. */
  let held: { prefix: string; go: () => void; wait: Promise<void>; over?: boolean }[]
  const scrolled: string[] = []

  const hold = (prefix: string) => {
    let go = () => {}
    const wait = new Promise<void>(r => (go = r))
    const one: (typeof held)[number] = { prefix, go, wait }
    held.push(one)
    return async () => {
      one.over = true
      await act(async () => {
        go()
        await new Promise(r => setTimeout(r, 20))
      })
    }
  }
  const made = ({ id, place, minute, unread = false, account = ADA, conversation }: Made): ThreadJson => {
    const at = new Date(Date.UTC(2026, 0, 1, 0, minute)).toISOString()
    const from = { email: 'zoe@example.net', name: 'Zoe' }
    const to = [{ email: account, name: null }]
    return {
      id, subject: `About ${id}`, mailbox: place, quiet: null, unread, flagged: false, hasAttachments: false, messageCount: 1, account, conversation: conversation ?? id,
      latest: { id: `${id}:m`, from, to, at, snippet: 'Hello' },
      messages: [{ id: `${id}:m`, from, to, cc: [], at, snippet: 'Hello', subject: `About ${id}`, hasAttachments: false, first: true }],
    }
  }
  const page = (url: string) => {
    const q = new URL(url, 'http://mail').searchParams
    const shown = mail.filter(t => accounts.includes(t.account ?? ADA))
    const common = { me: accounts[0] ?? null, mine: accounts }
    if (q.has('ids')) return { ...common, threads: shown.filter(t => q.get('ids')!.split(',').includes(t.id)).map(made), next: null }
    const all = shown.filter(t => t.place === q.get('place')).sort((a, b) => b.minute - a.minute || (a.id < b.id ? 1 : -1))
    const cursor = (t: Made) => `${t.minute}:${t.id}`
    const from = all.slice(all.findIndex(t => cursor(t) === q.get('before')) + 1)
    const at = most === null ? -1 : all.findIndex(t => q.get('through')?.split(',').includes(t.id))
    const size = at >= 0 && at < most! ? Math.max(pageSize, at + 2) : pageSize
    const threads = from.slice(0, size)
    return {
      ...common, threads: threads.map(made), next: from.length > size ? cursor(threads.at(-1)!) : null, total: all.length,
      totals: Object.fromEntries(accounts.map(a => [a, all.filter(t => (t.account ?? ADA) === a).length])),
    }
  }

  beforeEach(() => {
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    // More of it than a page in the Inbox, each conversation read unless it says not.
    mail = [...Array.from({ length: 6 }, (_, i) => ({ id: `gmail:${ADA}:t:in${i}`, place: 'inbox', minute: 100 - i })), ...['a', 'b', 'c'].map((x, i) => ({ id: `gmail:${ADA}:t:ar${x}`, place: 'archive', minute: 50 - i }))]
    accounts = [ADA]
    asked = []
    held = []
    pageSize = 100
    most = 500
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('EventSource', undefined)
    const steps = new Map<string, typeof mail>()
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      await held.find(h => !h.over && url.startsWith(h.prefix))?.wait
      if (url === '/api/accounts') return Response.json({ accounts: accounts.map(a => ({ id: `gmail:${a}`, email: a, name: null, state: 'signed-in' })), canSignIn: true, signIn: null })
      if (init?.method === 'DELETE') {
        accounts = accounts.filter(a => !url.endsWith(a))
        return Response.json({ revoked: true })
      }
      if (url === '/api/threads/change') {
        const { threads, unread, mailbox, step, undo } = JSON.parse(String(init!.body)) as { threads: string[]; unread?: boolean; mailbox?: string; step?: string; undo?: string }
        if (undo) steps.get(undo)?.forEach(was => Object.assign(mail.find(t => t.id === was.id)!, was))
        if (step) steps.set(step, mail.filter(t => threads.includes(t.id)).map(t => ({ ...t })))
        for (const t of mail) if (threads.includes(t.id)) Object.assign(t, unread !== undefined && { unread }, mailbox !== undefined && { place: mailbox })
        return Response.json({ failed: [] })
      }
      if (url.startsWith('/api/threads?')) return Response.json(page(input))
      if (url.endsWith('/bodies')) return Response.json({ messages: [] })
      if (url.startsWith('/api/search')) return Response.json({ hits: [] })
      return new Response('{}', { status: 404 })
    }))
    scrolled.length = 0
    vi.spyOn(HTMLElement.prototype, 'scrollIntoView').mockImplementation(function (this: HTMLElement) {
      if (this.dataset.thread) scrolled.push(this.dataset.thread)
    })
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    vi.restoreAllMocks()
  })

  const rows = () => [...document.querySelectorAll<HTMLElement>('[role="option"][data-thread]')]
  const row = (id: string) => rows().find(r => r.dataset.thread!.endsWith(`:${id}`))!
  const short = (id: string | undefined) => id?.split(':').at(-1)
  const selected = () => rows().filter(r => r.getAttribute('aria-selected') === 'true').map(r => short(r.dataset.thread))
  const settle = () => act(() => new Promise(r => setTimeout(r, 20)))
  const heading = () => document.querySelector('.list-title h2')?.firstChild?.textContent
  const reading = () => document.querySelector('.reader h1')?.textContent ?? null
  const unread = (id: string) => row(id).dataset.unread === 'true'
  const mailbox = (name: RegExp, at = 0) => fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getAllByRole('button', { name })[at]!)
  const left = () => JSON.parse(localStorage.getItem(KEY) ?? 'null') as { place: string; threads: string[] } | null
  const leave = (place: string, ...ids: string[]) => localStorage.setItem(KEY, JSON.stringify({ place, threads: ids.map(id => (id.includes(':') ? id : `gmail:${ADA}:t:${id}`)) }))
  const markedRead = () => asked.filter(a => a.startsWith('POST /api/threads/change')).length

  /** Mail started afresh (its modules too), as main.tsx starts it. */
  const start = async (then: 'loaded' | 'loading' = 'loaded') => {
    cleanup()
    vi.resetModules()
    asked = []
    const { loadFromService } = await import('./source')
    const { replaceThreads } = await import('./store')
    const app = await import('./app')
    replaceThreads([])
    const loading = loadFromService()
    render(<StrictMode><app.App /></StrictMode>)
    if (then === 'loaded') await act(async () => void (await loading))
    await settle()
    return { ...app, loading }
  }

  it('the place and the message, whatever came above it, read in the reader and its row in view', async () => {
    await start()
    mailbox(/^Archive/)
    fireEvent.click(row('arb'))
    await settle()
    expect(left()).toEqual({ place: 'archive', threads: [`gmail:${ADA}:t:arb`] })
    mail.push({ id: `gmail:${ADA}:t:new`, place: 'archive', minute: 900, unread: true })
    scrolled.length = 0
    await start()
    expect(heading()).toBe('Archive')
    expect(selected()).toEqual(['arb'])
    expect(reading()).toContain('arb')
    expect(scrolled.map(short)).toContain('arb')
    expect(unread('new')).toBe(true)
    expect(markedRead()).toBe(0)
  })

  it('its place is asked for first, and never another place or message shown meanwhile', async () => {
    leave('archive', 'arb')
    const letGo = hold('/api/threads?place=archive')
    await start('loading')
    expect(asked.filter(a => a.includes('place='))[0]).toContain('place=archive')
    expect(heading()).toBe('Archive')
    expect([selected(), reading(), document.body.textContent!.includes('No message selected')]).toEqual([[], null, false])
    expect(left()!.threads).toHaveLength(1)
    await letGo()
    expect([selected(), reading()]).toEqual([['arb'], 'About ' + `gmail:${ADA}:t:arb`])
  })

  it('stays selected, though its place answers before anything else has', async () => {
    leave('archive', 'arb')
    let letGo = () => {}
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      await new Promise<void>(r => String(url).startsWith('/api/threads?place=archive') && (letGo = r))
      return real(url, init)
    })
    // As React runs in the app: its updates wait their turn, as they don't in act.
    vi.stubGlobal('IS_REACT_ACT_ENVIRONMENT', false)
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const { replaceThreads } = await import('./store')
    const { App } = await import('./app')
    replaceThreads([])
    void loadFromService()
    const root = createRoot(document.body.appendChild(document.createElement('div')))
    root.render(<App />)
    const wait = () => new Promise(r => setTimeout(r, 100))
    await wait()
    letGo()
    await wait()
    const now = [selected(), left()!.threads.map(short)]
    root.unmount()
    document.body.replaceChildren()
    expect(now).toEqual([['arb'], ['arb']])
  })

  const listedNow = () => rows().map(r => short(r.dataset.thread))
  const pagesAfter = () => asked.filter(a => a.includes('before=')).length

  it('a message below the first page: the page reaches through it, with none missing above, and the next starts after', async () => {
    pageSize = 2
    leave('inbox', 'in3')
    const letGo = hold('/api/threads?place=inbox')
    await start('loading')
    expect([selected(), screen.queryByText('Inbox is empty.')]).toEqual([[], null])
    scrolled.length = 0
    await letGo()
    expect([listedNow(), selected(), [...new Set(scrolled.map(short))]]).toEqual([['in0', 'in1', 'in2', 'in3', 'in4'], ['in3'], ['in3']])
    expect(asked.filter(a => a.includes('ids='))).toEqual([])
    // Brought into view once: the list is the person's from then on.
    const { refreshThreads } = await import('./source')
    mail.push({ id: `gmail:${ADA}:t:new`, place: 'inbox', minute: 900 })
    scrolled.length = 0
    await act(() => refreshThreads([`gmail:${ADA}:t:new`]))
    expect(scrolled).toEqual([])
    fireEvent.scroll(screen.getByRole('listbox'))
    await settle()
    expect([pagesAfter(), listedNow()]).toEqual([1, ['new', 'in0', 'in1', 'in2', 'in3', 'in4', 'in5']])
  })

  it('the first thing done there goes to its neighbours: the next newer message, the one below it', async () => {
    pageSize = 2
    const act1 = async (act: () => void) => {
      leave('inbox', 'in3')
      await start()
      act()
      await settle()
      return selected()
    }
    expect(await act1(() => fireEvent.keyDown(screen.getByRole('listbox'), { key: 'ArrowUp' }))).toEqual(['in2'])
    expect(await act1(() => fireEvent.keyDown(screen.getByRole('listbox'), { key: 'ArrowDown' }))).toEqual(['in4'])
    const del = () => {
      mail[3]!.place = 'trash'
      fireEvent.keyDown(screen.getByRole('listbox'), { key: 'Delete' })
    }
    expect(await act1(del)).toEqual(['in4'])
  })

  it('too far down, or from a service from before: the plain first page, and selected only if it is there', async () => {
    pageSize = 2
    // Flagged as well, so another place's page brings it: still not there, as the mail above it isn't.
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => (String(url).includes('place=flagged') ? Response.json({ ...page('/?place=none'), threads: [made(mail[3]!)] }) : real(url, init)))
    for (most of [3, null]) {
      leave('inbox', 'in3')
      await start()
      expect([listedNow(), selected(), left()]).toEqual([['in0', 'in1', 'in3'], [], { place: 'inbox', threads: [] }])
    }
    leave('inbox', 'in1')
    await start()
    expect(selected()).toEqual(['in1'])
  })

  it('a search starts at its top, not at the message Mail opened on, nor at one gone on to', async () => {
    leave('inbox', 'in3')
    await start()
    const list = () => screen.getByRole('listbox')
    const search = async (value: string) => {
      scrolled.length = 0
      fireEvent.change(screen.getByLabelText('Search mail'), { target: { value } })
      await settle()
    }
    await search('About')
    expect([selected(), scrolled]).toEqual([['in3'], []])
    // Back from it, the row is in view again.
    await search('')
    expect(scrolled.map(short)).toContain('in3')
    fireEvent.keyDown(list(), { key: 'ArrowDown' })
    await settle()
    await search('About')
    expect([selected(), scrolled]).toEqual([['in4'], []])
  })

  it('a search from one far down, found by the service: its top, though its row is among the results', async () => {
    leave('inbox', 'in3')
    await start()
    const real = vi.mocked(fetch).getMockImplementation()!
    const hits = [0, 1, 3].map(i => ({ thread: made(mail[i]!), score: 9 - i, passage: 'Hello', from: null, at: null }))
    const letGo = hold('the answer')
    const { wait } = held.at(-1)!
    vi.mocked(fetch).mockImplementation(async (url, init) => (String(url).startsWith('/api/search') ? wait.then(() => Response.json({ hits })) : real(url, init)))
    screen.getByRole('listbox').scrollTop = 500
    scrolled.length = 0
    // None of the words are in the mail here, so the list is empty until the service answers.
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'elsewhere' } })
    await settle()
    expect(rows()).toHaveLength(0)
    await letGo()
    await waitFor(() => expect(selected()).toEqual(['in3']))
    expect([screen.getByRole('listbox').scrollTop, scrolled]).toEqual([0, []])
  })

  it('a search from an ordinary mailbox, scrolled far: at its top, each new one too; leaving it, the mailbox where it was', async () => {
    await start()
    // The page's own rows are what is looked at: the service's answer, that it found none, would take them away.
    hold('/api/search')
    const list = () => screen.getByRole('listbox')
    const scrollTo = (top: number) => {
      fireEvent.wheel(list(), { deltaY: 40 })
      list().scrollTop = top
      fireEvent.scroll(list())
    }
    const search = async (value: string) => {
      scrolled.length = 0
      fireEvent.change(screen.getByLabelText('Search mail'), { target: { value } })
      await settle()
    }
    // Rows 200 high, and, as rows not drawn yet only have a guessed height, 300 high once back from a search.
    let high = 200
    vi.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockImplementation(() => high)
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(function (this: HTMLElement) {
      return { top: this.dataset.thread ? rows().indexOf(this) * high - list().scrollTop : 0 } as DOMRect
    })
    vi.mocked(HTMLElement.prototype.scrollIntoView).mockImplementation(function (this: HTMLElement, o) {
      if ((o as ScrollIntoViewOptions).block === 'start') list().scrollTop = rows().indexOf(this) * high
      else scrolled.push(this.dataset.thread!)
    })
    scrollTo(500)
    await search('About')
    high = 300
    expect([selected(), list().scrollTop, scrolled]).toEqual([['in0'], 0, []])
    // Other words, after scrolling: another search.
    scrollTo(300)
    await search('Hello')
    expect([list().scrollTop, scrolled]).toEqual([0, []])
    // Not scrolled back, though rows come in, once it is scrolled.
    scrollTo(200)
    const { refreshThreads } = await import('./source')
    mail.push({ id: `gmail:${ADA}:t:new`, place: 'inbox', minute: 900 })
    await act(() => refreshThreads([`gmail:${ADA}:t:new`]))
    expect([list().scrollTop, scrolled]).toEqual([200, []])
    await search('')
    // The third row, 100 of it above, as it was; the new one is above it too.
    expect([selected(), list().scrollTop, scrolled]).toEqual([['in0'], 3 * high + 100, []])
    // Another message chosen in the search: in view in the mailbox.
    await search('About')
    fireEvent.click(row('in4'))
    await settle()
    await search('')
    expect([selected(), [...new Set(scrolled.map(short))]]).toEqual([['in4'], ['in4']])
    // One in sight stays in sight, though mail the search found comes in above it.
    scrollTo(rows().indexOf(row('in4')) * high - 100)
    await search('About')
    await search('')
    expect([selected(), [...new Set(scrolled.map(short))]]).toEqual([['in4'], ['in4']])
  })

  it('Next message and Archive in a search not moved in: the row gone on to is scrolled to, and stays so', async () => {
    await start()
    // As above: the page's own rows, with no answer to take them away.
    hold('/api/search')
    const { refreshThreads } = await import('./source')
    const key = async (k: string, mods: object) => {
      scrolled.length = 0
      fireEvent.keyDown(document.body, { key: k, code: k, ctrlKey: true, ...mods })
      await settle()
    }
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'About' } })
    await settle()
    await key('ArrowDown', { altKey: true })
    expect([selected(), scrolled.map(short)]).toEqual([['in1'], ['in1']])
    screen.getByRole('listbox').scrollTop = 300
    mail.push({ id: `gmail:${ADA}:t:new`, place: 'inbox', minute: 900 })
    await act(() => refreshThreads([`gmail:${ADA}:t:new`]))
    expect(screen.getByRole('listbox').scrollTop).toBe(300)
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'Hello' } })
    await settle()
    expect([selected(), screen.getByRole('listbox').scrollTop]).toEqual([['in1'], 0])
    mail[1]!.place = 'trash'
    await key('Backspace', {})
    expect([selected(), scrolled.map(short)]).toEqual([['in2'], ['in2']])
  })

  /** Searches for `value`; '' leaves the search. */
  const searchFor = async (value: string) => {
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value } })
    await settle()
  }
  /** The service finds these, whatever the words. */
  const finds = (...at: number[]) => {
    const real = vi.mocked(fetch).getMockImplementation()!
    const hits = () => at.map(i => ({ thread: made(mail[i]!), score: 9 - i, passage: 'Hello', from: null, at: null }))
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      const answer = await real(url, init)
      return String(url).startsWith('/api/search') ? Response.json({ hits: hits() }) : answer
    })
  }

  /** The service's search in pages: [pages] of mail's indexes, each page's `next` naming the one after it. */
  const findsInPages = (...pages: number[][]) => {
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      const u = decodeURIComponent(String(url))
      if (!u.startsWith('/api/search')) return real(url, init)
      const at = Number(new URL(u, 'http://mail').searchParams.get('after')?.split(':')[1] ?? 0)
      // Best first across the pages, as the service ranks them.
      const before = pages.slice(0, at).flat().length
      const hits = pages[at]!.map((i, n) => ({ thread: made(mail[i]!), score: 9 - before - n, passage: 'Hello', from: null, at: null }))
      return Response.json({ hits, next: at + 1 < pages.length ? `1800000000000:${at + 1}` : null })
    })
  }

  it('a search the service answers a page at a time: the pages after come as the list ends, each asked for once (issue #285)', async () => {
    await start()
    findsInPages([0, 1], [2, 3], [5])
    await searchFor('hello')
    // A list too short to scroll asks for the next page at once, until there are no more.
    await waitFor(() => expect(searches()).toHaveLength(3))
    await settle()
    expect(searches()).toEqual(['/api/search?q=hello&limit=60', '/api/search?q=hello&limit=60&after=1800000000000:1', '/api/search?q=hello&limit=60&after=1800000000000:2'])
    expect(listedNow()).toEqual(['in0', 'in1', 'in2', 'in3', 'in5'])
  })

  it('a later page goes below the rows already there, though its mail is newer: results in the order the service ranked them (issue #285)', async () => {
    await start()
    findsInPages([3, 4], [0])
    await searchFor('hello')
    await waitFor(() => expect(searches()).toHaveLength(2))
    await settle()
    expect(listedNow()).toEqual(['in3', 'in4', 'in0'])
  })

  it('a long list of results asks for the page after when it is scrolled near its end, and again after one that failed (issue #285)', async () => {
    mail.push(...Array.from({ length: 60 }, (_, i) => ({ id: `gmail:${ADA}:t:old${i}`, place: 'archive', minute: 40 - i })))
    const old = mail.map((_, i) => i).slice(-60)
    await start()
    findsInPages(old, [0])
    await searchFor('hello')
    await waitFor(() => expect(listedNow()).toHaveLength(60))
    await settle()
    // Long enough to scroll: nothing more is asked for until it is.
    expect(searches()).toHaveLength(1)
    const answering = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => (String(url).includes('after=') ? new Response('', { status: 500 }) : answering(url, init)))
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    fireEvent.scroll(screen.getByRole('listbox'))
    await settle()
    expect([searches().length, listedNow().length]).toEqual([2, 60])
    vi.mocked(fetch).mockImplementation(answering)
    fireEvent.scroll(screen.getByRole('listbox'))
    await waitFor(() => expect(listedNow()).toHaveLength(61))
    expect(listedNow().at(-1)).toBe('in0')
  })

  it("a search's next page that comes after the words changed is dropped (issue #285)", async () => {
    await start()
    findsInPages([0, 1], [2, 3])
    const letGo = hold('/api/search?q=hello&limit=60&after=')
    await searchFor('hello')
    await waitFor(() => expect(searches()).toHaveLength(2))
    findsInPages([4])
    await searchFor('hello there')
    await waitFor(() => expect(listedNow()).toEqual(['in4']))
    await letGo()
    expect(listedNow()).toEqual(['in4'])
  })

  it('a search the service answered: what is moved to the Trash leaves the results, and Undo brings it back', async () => {
    await start()
    finds(1, 2, 3)
    await searchFor('elsewhere')
    await waitFor(() => expect(listedNow()).toEqual(['in1', 'in2', 'in3']))
    fireEvent.click(row('in2'))
    fireEvent.keyDown(screen.getByRole('listbox'), { key: 'Delete' })
    await settle()
    expect([listedNow(), selected()]).toEqual([['in1', 'in3'], ['in3']])
    const { undo } = await import('./store')
    act(() => void undo())
    await settle()
    expect(listedNow()).toEqual(['in1', 'in2', 'in3'])
  })

  it('a message chosen in a search, below the pages loaded: leaving it, one run of rows to the message, kept in sight (issue #109)', async () => {
    pageSize = 2
    finds(3)
    let inSight = true
    vi.spyOn(HTMLElement.prototype, 'getBoundingClientRect').mockImplementation(() => (inSight ? { top: 0, bottom: 10 } : { top: 0, bottom: 0 }) as DOMRect)
    const chosen = async () => {
      localStorage.clear()
      localStorage.setItem('mail.firstLook', 'seen 2')
      await start()
      await searchFor('elsewhere')
      await waitFor(() => expect(rows()).toHaveLength(1))
      fireEvent.click(row('in3'))
      const letGo = hold('/api/threads?place=inbox&limit=100&through=')
      await searchFor('')
      // Scrolled to its end: the pages above the message aren't asked for one by one.
      fireEvent.scroll(screen.getByRole('listbox'))
      await settle()
      expect([pagesAfter(), listedNow(), selected()]).toEqual([0, ['in0', 'in1', 'in3'], ['in3']])
      scrolled.length = 0
      return async () => {
        await letGo()
        held = []
      }
    }
    await (await chosen())()
    expect([listedNow(), selected(), scrolled.map(short)]).toEqual([['in0', 'in1', 'in2', 'in3', 'in4'], ['in3'], ['in3']])
    fireEvent.scroll(screen.getByRole('listbox'))
    await settle()
    expect([pagesAfter(), listedNow().at(-1)]).toEqual([1, 'in5'])
    // Here now: a search over it and back asks for nothing.
    await searchFor('elsewhere')
    await searchFor('')
    expect(asked.filter(a => a.includes('through='))).toHaveLength(1)

    // The person scrolls away before they come: the list stays where it is.
    const letGo = await chosen()
    inSight = false
    await letGo()
    expect([listedNow(), selected(), scrolled]).toEqual([['in0', 'in1', 'in2', 'in3', 'in4'], ['in3'], []])
  })

  it('one chosen in a search further down than the service reaches stays selected and open, the list paged as before', async () => {
    pageSize = 2
    most = 3
    finds(4)
    await start()
    await searchFor('elsewhere')
    await waitFor(() => expect(rows()).toHaveLength(1))
    fireEvent.click(row('in4'))
    await searchFor('')
    expect([listedNow(), selected(), pagesAfter()]).toEqual([['in0', 'in1', 'in2', 'in3', 'in4'], ['in4'], 1])
    expect(reading()).toContain('in4')
  })

  it('a search for a sender alone asks the service, which has their mail below the pages loaded too (issue #134)', async () => {
    pageSize = 2
    finds(0, 1, 5)
    await start()
    await searchFor('from:zoe@example.net')
    await waitFor(() => expect(rows().map(r => short(r.dataset.thread))).toContain('in5'))
    expect(vi.mocked(fetch).mock.calls.map(c => decodeURIComponent(String(c[0]))).filter(u => u.startsWith('/api/search'))).toEqual(['/api/search?q=&limit=200&from=zoe@example.net'])
  })

  const searches = () => vi.mocked(fetch).mock.calls.map(c => decodeURIComponent(String(c[0]))).filter(u => u.startsWith('/api/search'))

  it('a search with no words asks the service for what is below the pages loaded: unread, flagged, a date (issue #135)', async () => {
    pageSize = 2
    mail[5]!.unread = true
    finds(5)
    await start()
    await searchFor('unread')
    await waitFor(() => expect(listedNow()).toEqual(['in5']))
    await searchFor('flagged since may')
    await waitFor(() => expect(searches()).toHaveLength(2))
    expect(searches()[0]).toBe('/api/search?q=&limit=200&unread=1')
    // The latest May begun, from midnight where this runs.
    const now = new Date()
    const may = new Date(now.getFullYear() - (now.getMonth() < 4 ? 1 : 0), 4, 1)
    expect(searches()[1]).toBe(`/api/search?q=&limit=200&since=${may.toISOString()}&flagged=1`)
  })

  it('nothing found yet says it is searching, after a moment, never "Nothing matches"; then what the service says (issue #135)', async () => {
    await start()
    const letGo = hold('/api/search')
    const said = () => document.querySelector('.list-empty')?.textContent
    const count = () => document.querySelector('.understood .list-count')?.textContent
    await searchFor('elsewhere')
    expect([said(), count()]).toEqual(['', undefined])
    await waitFor(() => expect(said()).toContain('Searching all mail'))
    expect(count()).toBeUndefined()
    await letGo()
    await waitFor(() => expect(said()).toBe('Nothing matches. Try fewer words.'))
    expect(count()).toBe('0 found')
  })

  it('nothing unread: its words fit a search that has none, once the service has answered (issue #135)', async () => {
    await start()
    const letGo = hold('/api/search')
    await searchFor('unread')
    expect(document.querySelector('.list-empty')?.textContent).toBe('')
    await letGo()
    await waitFor(() => expect(document.querySelector('.list-empty')?.textContent).toBe('No mail matches. Try another search.'))
  })

  it('a search left for another and typed again, and one cleared and typed again, each end with an answer (issue #135)', async () => {
    await start()
    const said = () => document.querySelector('.list-empty')?.textContent
    const letGo = hold('/api/search')
    await searchFor('elsewhere')
    await waitFor(() => expect(searches()).toHaveLength(1))
    await searchFor('elsewhere now')
    await searchFor('elsewhere')
    // Three where the words between were there long enough to be asked for, as on a slow computer.
    await waitFor(() => expect(searches().length).toBeGreaterThan(1))
    expect(said()).not.toContain('Nothing matches')
    await letGo()
    await waitFor(() => expect(said()).toBe('Nothing matches. Try fewer words.'))
    await searchFor('')
    const before = searches().length
    const letGoAgain = hold('/api/search')
    await searchFor('elsewhere')
    expect(said()).toBe('')
    await letGoAgain()
    await waitFor(() => expect(said()).toBe('Nothing matches. Try fewer words.'))
    expect(searches()).toHaveLength(before + 1)
  })

  it('Media in a search: the grid says nothing matches only once the service has answered, and the wait is said once (issue #135)', async () => {
    await start()
    const letGo = hold('/api/search')
    await searchFor('elsewhere')
    fireEvent.click(screen.getByRole('radio', { name: 'Media' }))
    await waitFor(() => expect(screen.getAllByText('Searching all mail')).toHaveLength(1))
    expect(screen.queryByText('No pictures or files match.')).toBeNull()
    await letGo()
    await waitFor(() => expect(screen.getByText('No pictures or files match.')).toBeTruthy())
    expect(screen.queryByText('Searching all mail')).toBeNull()
  })

  it('a search the service fails ends with what is here, and with nothing here says so, not "Nothing matches" (issue #135)', async () => {
    await start()
    vi.spyOn(console, 'warn').mockImplementation(() => {})
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => (String(url).startsWith('/api/search') ? new Response('{}', { status: 500 }) : real(url, init)))
    await searchFor('hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    await settle()
    expect(listedNow()).toHaveLength(mail.length)
    await searchFor('elsewhere')
    await waitFor(() => expect(document.querySelector('.list-empty')?.textContent).toBe('Mail couldn’t search all your mail. Try again in a moment.'))
  })

  it('an unread search with words: one read while the service was asked stays, though its answer leaves it out (issue #135)', async () => {
    mail[2]!.unread = mail[4]!.unread = true
    await start()
    finds(4)
    const letGo = hold('/api/search')
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    expect(listedNow()).toEqual(['in2', 'in4'])
    fireEvent.click(row('in2'))
    await settle()
    await letGo()
    await settle()
    // Below what the service ranked, as results are in the order ranked (#285).
    expect([listedNow(), selected(), unread('in2')]).toEqual([['in4', 'in2'], ['in2'], false])
  })

  it('an unread search with words: one read while the service was asked keeps its rank when the answer has it (#466)', async () => {
    mail[2]!.unread = mail[4]!.unread = true
    await start()
    // Found before the service heard that it was read.
    finds(2, 4)
    const letGo = hold('/api/search')
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    fireEvent.click(row('in2'))
    await settle()
    await letGo()
    await settle()
    expect([listedNow(), selected(), unread('in2')]).toEqual([['in2', 'in4'], ['in2'], false])
  })

  it('an unread search the service fails: what was read in it stays, before it fails and after (#466)', async () => {
    mail[2]!.unread = mail[4]!.unread = true
    await start()
    const warned = vi.spyOn(console, 'warn').mockImplementation(() => {})
    const letGo = hold('/api/search')
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      const answer = await real(url, init)
      return String(url).startsWith('/api/search') ? new Response('{}', { status: 500 }) : answer
    })
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    fireEvent.click(row('in2'))
    await settle()
    await letGo()
    await waitFor(() => expect(warned).toHaveBeenCalled())
    fireEvent.click(row('in4'))
    await settle()
    expect([listedNow(), selected(), unread('in2'), unread('in4'), searches().length]).toEqual([['in2', 'in4'], ['in4'], false, false, 1])
  })

  it('an unread search with words lets go of what was read in it once another kind is chosen, though the service is not asked again (#466)', async () => {
    mail[2]!.unread = mail[4]!.unread = true
    await start()
    finds(2, 4)
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    await settle()
    fireEvent.click(row('in2'))
    await settle()
    expect([listedNow(), unread('in2')]).toEqual([['in2', 'in4'], false])
    fireEvent.click(screen.getByRole('radio', { name: 'Messages' }))
    await settle()
    expect([listedNow(), unread('in4'), searches().length]).toEqual([['in4'], true, 1])
  })

  it('an unread search with words: what was only found here goes when the service answers without it, read later or not (#466)', async () => {
    mail[2]!.unread = mail[4]!.unread = true
    await start()
    finds(4)
    const letGo = hold('/api/search')
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    expect(listedNow()).toEqual(['in2', 'in4'])
    await letGo()
    await settle()
    expect(listedNow()).toEqual(['in4'])
    // Read on another device: the one the search shows stays, the other doesn't come back.
    const { setUnread } = await import('./store')
    act(() => void setUnread([mail[2]!.id, mail[4]!.id], false))
    await settle()
    expect([listedNow(), unread('in4')]).toEqual([['in4'], false])
  })

  it('an unread search the service answers in pages: one read stays in its place as the next page comes (#466)', async () => {
    for (const i of [1, 3, 5]) mail[i]!.unread = true
    await start()
    findsInPages([3, 1], [5])
    const letGo = hold('the next page')
    const answering = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      if (String(url).includes('&after=')) await held[0]!.wait
      return answering(url, init)
    })
    await searchFor('unread hello')
    await waitFor(() => expect(listedNow()).toEqual(['in3', 'in1']))
    fireEvent.click(row('in3'))
    await settle()
    fireEvent.click(row('in1'))
    await settle()
    expect([listedNow(), unread('in3'), unread('in1')]).toEqual([['in3', 'in1'], false, false])
    await letGo()
    await waitFor(() => expect(listedNow()).toEqual(['in3', 'in1', 'in5']))
    expect([selected(), unread('in5'), searches().length]).toEqual([['in1'], true, 2])
  })

  it('an unread search the service answers in pages: one read before it answered takes its rank when its page comes (#466)', async () => {
    for (const i of [1, 2, 3, 5]) mail[i]!.unread = true
    await start()
    findsInPages([3, 1], [5, 2])
    const letGo = hold('the first page')
    const answering = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => {
      if (String(url).startsWith('/api/search')) await held[0]!.wait
      return answering(url, init)
    })
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    fireEvent.click(row('in5'))
    await settle()
    await letGo()
    await waitFor(() => expect(listedNow()).toHaveLength(4))
    expect([listedNow(), selected(), unread('in5'), unread('in2')]).toEqual([['in3', 'in1', 'in5', 'in2'], ['in5'], false, true])
  })

  it('an unread search with words: a conversation’s other threads, read with the one chosen, stay too (#466)', async () => {
    for (const i of [2, 4, 5]) Object.assign(mail[i]!, { unread: true, conversation: i === 5 ? undefined : 'both' })
    await start()
    finds(2, 4, 5)
    await searchFor('unread hello')
    await waitFor(() => expect(searches()).toHaveLength(1))
    await settle()
    fireEvent.click(row('in4'))
    await settle()
    expect([listedNow(), selected(), ['in2', 'in4', 'in5'].map(unread)]).toEqual([['in2', 'in4', 'in5'], ['in4'], [false, false, true]])
  })

  it("what is here already stays when the service's answer lacks it: an unread one below a sender's newest 200", async () => {
    mail[4]!.unread = true
    finds(0, 1)
    await start()
    await searchFor('unread from:zoe@example.net')
    expect(listedNow()).toEqual(['in4'])
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(c => String(c[0]).startsWith('/api/search'))).toBe(true))
    await settle()
    expect(listedNow()).toEqual(['in4'])
  })

  it.each([0, 1, 2, 4])('Delete %i ms after a search is drawn: the place behind it goes on to the next message (issue #129)', async ms => {
    finds(1, 5)
    await start()
    fireEvent.click(row('in1'))
    await settle()
    // As the search's rows are drawn, and before React runs that drawing's effects: as a key pressed just then.
    let pressed = false
    const drawn = new MutationObserver(() => {
      if (pressed || selected()[0] !== 'in1' || rows().length !== 2) return
      pressed = true
      const press = (left: number): unknown => {
        if (left) return setTimeout(() => press(left - 1), 1)
        mail[1]!.place = 'trash'
        return document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Backspace', code: 'Backspace', ctrlKey: true, bubbles: true, cancelable: true }))
      }
      press(ms)
    })
    drawn.observe(document.body, { subtree: true, childList: true, attributes: true })
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'elsewhere' } })
    await waitFor(() => expect(mail[1]!.place).toBe('trash'))
    drawn.disconnect()
    await settle()
    await searchFor('')
    expect(selected()).toEqual(['in2'])
  })

  it('Delete as Show unread only, turned off from the Mac menu, is drawn: goes on to the next message (issue #129)', async () => {
    const { perform } = await import('@liberation-data/desk')
    const { Commands } = await import('./ui')
    mail[1]!.unread = mail[3]!.unread = true
    const { desk } = await start()
    act(() => void perform(desk, Commands.unreadOnly))
    fireEvent.click(row('in1'))
    await settle()
    expect([listedNow(), selected()]).toEqual([['in1', 'in3'], ['in1']])
    let pressed = false
    const drawn = new MutationObserver(() => {
      if (pressed || selected()[0] !== 'in1' || rows().length !== 6) return
      pressed = true
      mail[1]!.place = 'trash'
      document.body.dispatchEvent(new KeyboardEvent('keydown', { key: 'Backspace', code: 'Backspace', ctrlKey: true, bubbles: true, cancelable: true }))
    })
    drawn.observe(document.body, { subtree: true, childList: true, attributes: true })
    // Not by a key or click in the page: React runs the drawing's effects a moment after it.
    setTimeout(() => perform(desk, Commands.unreadOnly))
    await waitFor(() => expect(pressed).toBe(true))
    drawn.disconnect()
    await settle()
    expect([listedNow(), selected()]).toEqual([['in0', 'in2', 'in3', 'in4', 'in5'], ['in2']])
  })

  it('leaving a search selects what was selected before it, or the row that took its place, and reads nothing (issue #110)', async () => {
    mail[1]!.unread = mail[2]!.unread = mail[3]!.unread = true
    finds(1, 5)
    await start()
    const trash = async (at: number) => {
      mail[at]!.place = 'trash'
      fireEvent.keyDown(document.body, { key: 'Backspace', code: 'Backspace', ctrlKey: true })
      await settle()
    }
    await trash(0)
    expect([selected(), unread('in1')]).toEqual([['in1'], false])
    await searchFor('nothing at all like it')
    await searchFor('')
    expect([selected(), left()!.threads.map(short)]).toEqual([['in1'], ['in1']])
    // Taken out in the search: the one below it in the Inbox, not the next result, and unread until it is chosen.
    await searchFor('elsewhere')
    await waitFor(() => expect(selected()).toEqual(['in1']))
    await trash(1)
    const marked = markedRead()
    await searchFor('')
    expect([selected(), unread('in2'), markedRead(), left()!.threads.map(short)]).toEqual([['in2'], true, marked, ['in2']])
    fireEvent.click(row('in2'))
    await settle()
    expect(unread('in2')).toBe(false)
  })

  it('where nothing was left, rows coming in don’t scroll the list, though clicked and gone on from with a key', async () => {
    await start()
    const list = screen.getByRole('listbox')
    fireEvent.pointerDown(row('in3'))
    fireEvent.click(row('in3'))
    fireEvent.keyDown(list, { key: 'ArrowDown' })
    await settle()
    expect(selected()).toEqual(['in4'])
    scrolled.length = 0
    const { refreshThreads } = await import('./source')
    mail.push({ id: `gmail:${ADA}:t:new`, place: 'inbox', minute: 900 })
    await act(() => refreshThreads([`gmail:${ADA}:t:new`]))
    expect(scrolled).toEqual([])
  })

  it('a message gone, or moved to another place: the mailbox with nothing selected, then or later', async () => {
    leave('inbox', 'nowhere')
    await start()
    expect([heading(), selected()]).toEqual(['Inbox', []])
    expect(screen.getByText('No message selected')).toBeTruthy()
    leave('inbox', 'arb')
    await start()
    expect([heading(), selected()]).toEqual(['Inbox', []])
    expect(left()).toEqual({ place: 'inbox', threads: [] })
    expect(markedRead()).toBe(0)
    // Opened later, its place is like any other: the first row.
    mailbox(/^Archive/)
    await settle()
    expect(selected()).toEqual(['ara'])
  })

  it('found by its threads: in a conversation that another thread has joined since, under another id', async () => {
    mail[3]!.conversation = `gmail:${ADA}:t:in1`
    leave('inbox', 'gone', 'in3')
    await start()
    expect([rows().length, selected(), reading()]).toEqual([5, ['in1'], `About gmail:${ADA}:t:in1`])
  })

  it('loaded again at start, as some place failed: the one far down stays', async () => {
    pageSize = 2
    leave('inbox', 'in5')
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => (String(url).includes('place=trash') ? new Response('{}', { status: 500 }) : real(url, init)))
    const { loading } = await start()
    expect([await loading, selected()]).toEqual([false, ['in5']])
    vi.mocked(fetch).mockImplementation(real)
    const { loadFromService } = await import('./source')
    await act(async () => void (await loadFromService()))
    await settle()
    expect(selected()).toEqual(['in5'])
  })

  it('a place there is no more, or an account signed out of since: the Inbox, nothing selected', async () => {
    accounts = [ADA, BOB]
    for (const place of ['someday', 'outbox', 'archive|cy@example.org']) {
      leave(place, `gmail:cy@example.org:t:x`)
      await start()
      expect([place, heading(), selected()]).toEqual([place, 'Inbox', []])
      expect(left()).toEqual({ place: 'inbox', threads: [] })
    }
  })

  it('an unread list lets go of what was read in it for one account’s own mailbox, and that for every account’s (#466)', async () => {
    accounts = [ADA, BOB]
    mail[1]!.unread = mail[2]!.unread = mail[3]!.unread = true
    await start()
    fireEvent.click(screen.getByRole('radio', { name: 'Unread' }))
    fireEvent.click(row('in1'))
    await settle()
    expect([listedNow(), unread('in1')]).toEqual([['in1', 'in2', 'in3'], false])
    mailbox(/^Inbox/, 1)
    await settle()
    expect([listedNow(), selected()]).toEqual([['in2', 'in3'], []])
    fireEvent.click(row('in2'))
    await settle()
    mailbox(/^Inbox/)
    await settle()
    expect([listedNow(), selected(), unread('in3')]).toEqual([['in3'], [], true])
  })

  it('one account’s own mailbox; with that account the only one left, every account’s', async () => {
    accounts = [ADA, BOB]
    mail.push({ id: `gmail:${BOB}:t:b1`, place: 'archive', minute: 60, account: BOB }, { id: `gmail:${BOB}:t:b2`, place: 'archive', minute: 20, account: BOB })
    await start()
    mailbox(/^Archive/, 2)
    fireEvent.click(row('b2'))
    await settle()
    expect(left()).toEqual({ place: `archive|${BOB}`, threads: [`gmail:${BOB}:t:b2`] })
    await start()
    expect([heading(), rows().length, selected()]).toEqual(['Archive', 2, ['b2']])
    accounts = [BOB]
    await start()
    expect([heading(), selected()]).toEqual(['Archive', ['b2']])
    expect(left()!.place).toBe('archive')
  })

  it('coming back is not reading: one left unread stays so until it is chosen again', async () => {
    mail[2]!.unread = true
    leave('inbox', 'in2')
    await start()
    expect([selected(), unread('in2'), markedRead()]).toEqual([['in2'], true, 0])
    // A search over it and back, another list that holds it: not choosing it.
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'in2' } })
    await settle()
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: '' } })
    await settle()
    mailbox(/^Media/)
    await settle()
    mailbox(/^Inbox/)
    await settle()
    expect([selected(), unread('in2'), markedRead()]).toEqual([['in2'], true, 0])
    fireEvent.click(row('in2'))
    await settle()
    expect([selected(), unread('in2'), markedRead()]).toEqual([['in2'], false, 1])
  })

  it('asked for from a person’s page, it is read', async () => {
    mail[2]!.unread = true
    leave('inbox', 'in2')
    const { desk } = await start()
    act(() => {
      const id = desk.openInstance('person', { route: 'zoe@example.net' })
      desk.setRoute(id, 'zoe@example.net')
    })
    await settle()
    expect(unread('in2')).toBe(true)
    fireEvent.click(document.querySelectorAll('.person-threads button')[2]!)
    await settle()
    expect([selected(), unread('in2'), markedRead()]).toEqual([['in2'], false, 1])
  })

  it('then another chosen is read, and so is it when chosen after', async () => {
    mail[1]!.unread = mail[2]!.unread = true
    leave('inbox', 'in2')
    await start()
    fireEvent.click(row('in1'))
    await settle()
    expect([unread('in1'), unread('in2')]).toEqual([false, true])
    fireEvent.click(row('in2'))
    await settle()
    expect(unread('in2')).toBe(false)
  })

  it('what the person does first stands: a mailbox, a message, a search, a message being written', async () => {
    const before = async (act: () => void) => {
      leave('archive', 'arb')
      const letGo = hold('/api/threads?place=archive')
      const { desk } = await start('loading')
      act()
      await settle()
      await letGo()
      held = []
      return desk
    }
    await before(() => mailbox(/^Inbox/))
    expect([heading(), selected()]).toEqual(['Inbox', ['in0']])

    // Rows another place's page brought before the list's own.
    mail.push({ id: `gmail:${ADA}:t:early`, place: 'archive', minute: 70 })
    await before(() => {})
    expect(selected()).toEqual(['arb'])
    leave('archive', 'arb')
    const letGo = hold('/api/threads?place=archive')
    await start('loading')
    const { refreshThreads } = await import('./source')
    await act(() => refreshThreads([`gmail:${ADA}:t:early`]))
    fireEvent.click(row('early'))
    await letGo()
    held = []
    expect(selected()).toEqual(['early'])

    await before(() => fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'About' } }))
    expect(selected()).toEqual([])
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: '' } })
    await settle()
    expect([heading(), selected()]).toEqual(['Archive', []])

    // The mailbox already shown, chosen: no other place, so the message still comes.
    await before(() => mailbox(/^Archive/))
    expect([heading(), selected()]).toEqual(['Archive', ['arb']])

    const desk = await before(() => fireEvent.click(screen.getByRole('button', { name: 'New message' })))
    expect(desk.getState().stack.some(id => id.startsWith('compose'))).toBe(true)
    expect([heading(), selected()]).toEqual(['Archive', []])
  })

  it('a search isn’t remembered, only the mailbox behind it', async () => {
    leave('archive', 'arb')
    await start()
    fireEvent.change(screen.getByLabelText('Search mail'), { target: { value: 'About' } })
    await settle()
    fireEvent.click(row('in3'))
    await settle()
    expect(left()).toEqual({ place: 'archive', threads: [`gmail:${ADA}:t:arb`] })
  })

  it('Media and Drafts are places only: nothing in them is opened', async () => {
    mail.push({ id: `gmail:${ADA}:t:d1`, place: 'drafts', minute: 10 })
    await start()
    mailbox(/^Media/)
    await settle()
    expect(left()).toEqual({ place: 'media', threads: [] })
    await start()
    expect(screen.getByLabelText('Search Media')).toBeTruthy()
    mailbox(/^Drafts/)
    await settle()
    expect(left()).toEqual({ place: 'drafts', threads: [] })
    await start()
    expect([heading(), rows().length, selected()]).toEqual(['Drafts', 1, []])
  })

  it('its window closed and opened again: the message chosen meanwhile, not only one its first page was asked for', async () => {
    const { desk } = await start()
    for (const [place, id] of [[/^Inbox/, 'in2'], [/^Archive/, 'arb']] as const) {
      mailbox(place)
      fireEvent.click(row(id))
      await settle()
      act(() => desk.close('mail'))
      await settle()
      expect(rows()).toEqual([])
      act(() => void desk.open('mail'))
      await settle()
      expect([selected(), left()!.threads.map(short)]).toEqual([[id], [id]])
    }
  })

  it('a search in a window of its own neither opens there nor changes it', async () => {
    leave('archive', 'arb')
    const { desk } = await start()
    act(() => {
      const id = desk.openInstance('mail', { route: 'search:About' })
      desk.setRoute(id, 'search:About')
      desk.close('mail')
    })
    await settle()
    expect(screen.getByLabelText<HTMLInputElement>('Search mail').value).toBe('About')
    fireEvent.click(row('in3'))
    mailbox(/^Sent/)
    await settle()
    expect(left()).toEqual({ place: 'archive', threads: [`gmail:${ADA}:t:arb`] })
  })

  it('signing out of an account forgets what names it, and of the last one everything', async () => {
    accounts = [ADA, BOB]
    await start()
    fireEvent.click(row('in3'))
    await settle()
    const { signOut } = await import('./accounts')
    await act(async () => void (await signOut(`gmail:${ADA}`)))
    await settle()
    expect(left()).toEqual({ place: 'inbox', threads: [] })
    await act(async () => void (await signOut(`gmail:${BOB}`)))
    await settle()
    expect(localStorage.getItem(KEY)).toBeNull()
  })

  it('with nothing kept, or nothing readable, it opens as the first time', async () => {
    for (const kept of [null, 'not JSON', '{"place":3}']) {
      localStorage.clear()
      localStorage.setItem('mail.firstLook', 'seen 2')
      if (kept) localStorage.setItem(KEY, kept)
      await start()
      expect([heading(), selected()]).toEqual(['Inbox', ['in0']])
    }
  })

  it('the first sign-in opens as the first time: nowhere was left while Mail only waited for one', async () => {
    accounts = []
    const real = vi.mocked(fetch).getMockImplementation()!
    vi.mocked(fetch).mockImplementation(async (url, init) => (!accounts.length && String(url).startsWith('/api/threads') ? new Response('{}', { status: 503 }) : real(url, init)))
    await start()
    expect(screen.queryByLabelText('Search mail')).toBeNull()
    accounts = [ADA]
    const { refreshAccounts } = await import('./accounts')
    const { loadFromService } = await import('./source')
    await act(async () => {
      await refreshAccounts()
      await loadFromService()
    })
    await settle()
    expect([heading(), selected()]).toEqual(['Inbox', ['in0']])
  })

  it('the made-up mail opens on its welcome, and keeps nothing', async () => {
    leave('archive', 'arb')
    const kept = localStorage.getItem(KEY)
    vi.stubEnv('VITE_MAIL_SOURCE', 'fake')
    vi.resetModules()
    const { App } = await import('./app')
    render(<App />)
    await settle()
    expect([heading(), rows().some(r => r.dataset.thread === 't-banksia' && r.getAttribute('aria-selected') === 'true')]).toEqual(['Inbox', true])
    mailbox(/^Sent/)
    await settle()
    expect(localStorage.getItem(KEY)).toBe(kept)
  })
})
