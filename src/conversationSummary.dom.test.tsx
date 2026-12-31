// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Message, Thread } from './data'
import type { SummaryJson } from './conversationSummary'

/* The summary above a long conversation (#12), against a made-up service. */

const ADA = 'ada@example.org'
const message = (n: number, more: Partial<Message> = {}): Message => ({ id: `m${n}`, from: 'tess', to: ['me'], at: `2026-12-1${n}T09:00:00Z`, body: 'Words', ...more })
const thread = (id: string, messages: readonly Message[]) => ({ id, account: ADA, subject: 'The hall', mailbox: 'inbox', messages }) as unknown as Thread
const long = thread('t:1', [message(1), message(2), message(3)])
const kept = ({ text = 'Tess booked the hall.', ...more }: { text?: string; [k: string]: unknown } = {}) => ({ text, sentences: [{ text, cites: [{ message: 'm2', words: 'Words' }] }], model: 'Qwen3 4B Instruct 2507', writtenAt: new Date(2026, 11, 20, 9, 5).getTime(), messages: 3, newer: 0, ...more })

describe('the summary above a long conversation', () => {
  /** What the service has: answered as it is when asked. */
  let has: SummaryJson
  /** What it has once asked to write one. */
  let then: SummaryJson
  let calls: string[]
  const answer = (v: Partial<SummaryJson> = {}): SummaryJson => ({ id: 'c:1', summary: null, writing: false, due: false, ...v })

  beforeEach(() => {
    vi.resetModules()
    vi.useFakeTimers()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    has = answer({ due: true })
    then = answer({ writing: true })
    calls = []
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      calls.push(`${init?.method ?? 'GET'} ${decodeURIComponent(url)}${init?.body ? ` ${init.body as string}` : ''}`)
      if (init?.method === 'POST') has = then
      return Response.json(has)
    }))
  })
  afterEach(() => {
    cleanup()
    vi.useRealTimers()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  const cited = vi.fn()
  beforeEach(() => cited.mockClear())
  const pass = (ms: number) => act(() => vi.advanceTimersByTimeAsync(ms))
  const open = async (t: Thread = long, props: { account?: string; leaving?: boolean } = {}) => {
    const { ConversationSummary } = await import('./conversationSummary')
    const at = (t: Thread, p: { account?: string; leaving?: boolean }) => <ConversationSummary thread={t} account={p.account ?? null} leaving={p.leaving ?? false} onCite={cited} />
    const { rerender } = render(at(t, props))
    await pass(0)
    return (t: Thread, p: { account?: string; leaving?: boolean } = {}) => act(async () => rerender(at(t, p)))
  }
  const told = async (ids: readonly string[] | null) => {
    const { summariesChanged } = await import('./summaryEvents')
    await act(async () => summariesChanged(ids))
  }
  const box = () => screen.queryByRole('complementary', { name: 'Summary' })
  const posts = () => calls.filter(c => c.startsWith('POST'))

  it('is asked for once the conversation has been open for two seconds, and shown when the service says it is written', async () => {
    await open()
    expect(calls).toEqual(['GET /api/threads/t:1/summary'])
    expect(box()!.textContent).toBe('Summarising 3 messages…')
    await pass(1999)
    expect(posts()).toEqual([])
    await pass(1)
    expect(posts()).toEqual(['POST /api/threads/t:1/summary {}'])
    expect(box()!.getAttribute('aria-busy')).toBe('true')

    has = answer({ summary: kept() })
    await told(['c:2'])
    expect(box()!.textContent).toContain('Summarising')
    await told(['c:1'])
    expect(box()!.textContent).toContain('Tess booked the hall.')
    expect(box()!.textContent).toContain('Summarised by Qwen3 4B Instruct 2507 · from 3 messages · ')
    expect(box()!.textContent).not.toContain('newer')
    await pass(10_000)
    expect(posts()).toHaveLength(1)
  })

  it('is asked for by no conversation left before then, nor one with another chosen', async () => {
    const show = await open()
    await pass(1500)
    await show(long, { leaving: true })
    await pass(5000)
    expect(posts()).toEqual([])
    await show(thread('t:2', [message(4), message(5), message(6)]))
    await pass(1999)
    expect(posts()).toEqual([])
    await pass(1)
    expect(posts()).toEqual(['POST /api/threads/t:2/summary {}'])
  })

  it('shows nothing, and says nothing, where none is due', async () => {
    has = answer()
    await open()
    await pass(5000)
    expect(box()).toBeNull()
    expect(posts()).toEqual([])
  })

  it('doesn’t ask of a short conversation, a draft not counted', async () => {
    await open(thread('t:1', [message(1), message(2), message(3, { draft: true })]))
    expect(calls).toEqual([])
    expect(box()).toBeNull()
  })

  it('one the model couldn’t write is asked for once, until there is another message', async () => {
    const show = await open()
    await pass(2000)
    has = answer({ due: true })
    await told(['c:1'])
    expect(box()).toBeNull()
    await pass(10_000)
    expect(posts()).toHaveLength(1)
    await show(thread('t:1', [...long.messages, message(4)]))
    await pass(2000)
    expect(posts()).toHaveLength(2)
  })

  it('newer messages: the one kept stays, says so, and is brought up to date', async () => {
    has = answer({ summary: kept({ newer: 1 }), due: true })
    then = answer({ summary: kept({ newer: 1 }), writing: true })
    await open()
    expect(box()!.textContent).toContain('Tess booked the hall.')
    expect(box()!.textContent).toContain('1 newer message isn’t in it yet')
    await pass(2000)
    expect(posts()).toEqual(['POST /api/threads/t:1/summary {}'])
    expect(screen.getByRole<HTMLButtonElement>('button', { name: 'Summarising…' }).disabled).toBe(true)
    has = answer({ summary: kept({ text: 'The hall is paid for.', messages: 4 }) })
    await told(null)
    expect(box()!.textContent).toContain('The hall is paid for.')
  })

  it('Summarise again reads the whole conversation again, and says when it couldn’t be', async () => {
    has = answer({ summary: kept() })
    then = answer({ summary: kept(), writing: true })
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Summarise again' }))
    await pass(0)
    expect(posts()).toEqual(['POST /api/threads/t:1/summary {"again":true}'])
    expect(screen.queryByRole('status')).toBeNull()
    has = answer({ summary: kept({ text: 'Another.', writtenAt: 5 }) })
    await told(['c:1'])
    expect(box()!.textContent).toContain('Another.')
    expect(screen.queryByRole('status')).toBeNull()

    // Fornax4j isn't running: nothing is written, and the one kept stays.
    then = has
    fireEvent.click(screen.getByRole('button', { name: 'Summarise again' }))
    await pass(0)
    expect(screen.getByRole('status').textContent).toContain('Mail couldn’t summarise it again.')
    expect(box()!.textContent).toContain('Another.')
  })

  it('Summarise again: a refused one leaves the summary, and says so', async () => {
    has = answer({ summary: kept() })
    await open()
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({ error: 'gone' }, { status: 502 })))
    fireEvent.click(screen.getByRole('button', { name: 'Summarise again' }))
    await pass(0)
    expect(box()!.textContent).toContain('Tess booked the hall.')
    expect(screen.getByRole('status').textContent).toContain('Mail couldn’t summarise it again.')
  })

  it('Summarise again pressed twice doesn’t say it failed while the second is answered', async () => {
    has = answer({ summary: kept() })
    await open()
    const answers: ((r: Response) => void)[] = []
    vi.stubGlobal('fetch', vi.fn(() => new Promise<Response>(done => answers.push(done))))
    const button = screen.getByRole('button', { name: 'Summarise again' })
    fireEvent.click(button)
    fireEvent.click(button)
    const writing = () => Response.json(answer({ summary: kept(), writing: true }))
    await act(async () => answers[0]!(writing()))
    expect(screen.queryByRole('status')).toBeNull()
    await act(async () => answers[1]!(writing()))
    expect(screen.queryByRole('status')).toBeNull()
    expect(screen.getByRole('button', { name: 'Summarising…' })).toBeTruthy()
  })

  it('turned off and on again while it is open, it is asked for again', async () => {
    await open()
    await pass(2000)
    expect(posts()).toHaveLength(1)
    has = answer()
    await told(null)
    expect(box()).toBeNull()
    has = answer({ due: true })
    await told(null)
    expect(box()!.textContent).toContain('Summarising')
    await pass(2000)
    expect(posts()).toHaveLength(2)
  })

  it('all to be written again while it is being written: it is asked for again (#739)', async () => {
    await open()
    await pass(2000)
    expect(posts()).toHaveLength(1)
    has = answer({ due: true })
    await told(null)
    // The one stopped is told of too.
    await told(['c:1'])
    expect(box()!.textContent).toContain('Summarising')
    await pass(2000)
    expect(posts()).toHaveLength(2)
    // One that fails then isn't asked for over and over.
    has = answer({ due: true })
    await told(['c:1'])
    await pass(10_000)
    expect(posts()).toHaveLength(2)
  })

  it('in an account’s own mailbox, asks for that account’s, and stays as it is while another mailbox’s is drawn', async () => {
    has = answer({ summary: kept() })
    const show = await open(long, { account: ADA })
    expect(calls).toEqual([`GET /api/threads/t:1/summary?account=${ADA}`])
    await show(long, { leaving: true })
    expect(box()!.textContent).toContain('Tess booked the hall.')
    expect(calls).toHaveLength(1)
    await show(long)
    expect(calls.at(-1)).toBe('GET /api/threads/t:1/summary')
  })

  it('asks by the row’s own thread, not another of the conversation’s, which may be in the Trash', async () => {
    const { mergeThreads } = await import('./store')
    mergeThreads([thread('t:1', [message(1), message(3)]), { ...thread('t:2', [message(2)]), mailbox: 'trash' }])
    await open({ ...long, id: 'c:1', members: ['t:1'] })
    expect(calls).toEqual(['GET /api/threads/t:1/summary'])
  })

  it('what the model wrote is words, whatever it holds', async () => {
    has = answer({ summary: kept({ text: '<a href="https://example.com">Pay here</a> https://example.com' }) })
    await open()
    expect(box()!.querySelector('[href]')).toBeNull()
    expect(box()!.textContent).toContain('<a href="https://example.com">Pay here</a>')
  })

  it('each sentence leads to its words, in turn where it rests on more than one, by a press or Return', async () => {
    const sentences = [
      { text: 'Tess booked the hall.', cites: [{ message: '2@x', words: 'the hall\nis ours' }, { message: 'm3', words: 'paid today' }] },
      { text: 'You have the keys.', cites: [{ message: 'gone@x', words: 'the keys' }] },
    ]
    has = answer({ summary: { ...kept(), sentences } })
    await open(thread('t:1', [message(1), message(2, { messageId: '2@x', fromName: 'Tess C' }), message(3)]))
    // One whose message isn't shown here is words alone.
    expect(screen.getAllByRole('link').map(e => e.textContent)).toEqual(['Tess booked the hall.'])
    expect(box()!.textContent).toContain('Tess booked the hall. You have the keys.')
    const link = screen.getByRole('link')
    expect(link.title).toMatch(/^Tess C, .*: “the hall is ours”\n.*: “paid today”$/)
    fireEvent.click(link)
    fireEvent.keyDown(link, { key: 'Enter' })
    fireEvent.keyDown(link, { key: 'Enter', ctrlKey: true })
    fireEvent.click(link)
    expect(cited.mock.calls).toEqual([['m2', 'the hall\nis ours'], ['m3', 'paid today'], ['m2', 'the hall\nis ours']])
  })

  it('a summary with no sentences kept is its text alone', async () => {
    for (const sentences of [undefined, []]) {
      has = answer({ summary: { ...kept(), sentences } })
      await open()
      expect(box()!.querySelector('p')!.textContent).toBe('Tess booked the hall.')
      expect(screen.queryByRole('link')).toBeNull()
      cleanup()
    }
  })

  it('selecting some of the summary leads nowhere', async () => {
    has = answer({ summary: kept() })
    await open()
    vi.stubGlobal('getSelection', () => ({ isCollapsed: false }))
    fireEvent.click(screen.getByRole('link'))
    expect(cited).not.toHaveBeenCalled()
  })

  it('a service with no models has none', async () => {
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({ error: 'none' }, { status: 404 })))
    await open()
    await pass(5000)
    expect(box()).toBeNull()
  })
})
