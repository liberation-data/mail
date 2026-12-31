// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import type { Thread } from './data'
import type { QuietRule } from './quietRules'

const shop = 'news@shop.example'

describe('Tell Mail what’s wrong, with the service', () => {
  let kept: { rev: number; rules: QuietRule[] }
  let suggestion: unknown
  let status: number
  let running: boolean
  let available: boolean
  let threads: ((ids: string[]) => unknown) | null
  let hold: Promise<void> | null
  let refuse: boolean
  let lose: boolean
  let change: { moves: number; back: number; kept: number } | null
  const told = vi.fn()
  const counted = vi.fn()
  const put = vi.fn()
  let store: typeof import('./store')

  const start = async () => {
    vi.resetModules()
    const app = await import('./app')
    store = await import('./store')
    const { addPeople } = await import('./data')
    addPeople([{ id: shop, name: 'The Shop', email: shop, hue: 10 }])
    const t = (id: string, subject: string): Thread => ({ id, subject, mailbox: 'inbox', quiet: 'newsletter', unread: false, flagged: false, messages: [{ id: `${id}:1`, from: shop, to: ['me'], at: '2026-12-14T02:00:00.000Z', body: 'Hello.' }] })
    store.replaceThreads([t('q', 'New arrivals'), t('r', 'Your receipt')])
    render(<app.App />)
    act(() => app.desk.focus('mail'))
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name: /^Quiet/ }))
    fireEvent.click(await waitFor(() => document.getElementById('row-q')!))
    await screen.findByRole('button', { name: 'Always keep in Inbox…' })
  }
  beforeEach(() => {
    kept = { rev: 3, rules: [] }
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: 'receipt' }], model: 'Gemma 4 E4B' }
    status = 200
    running = true
    available = true
    threads = null
    hold = null
    refuse = false
    lose = false
    change = { moves: 1, back: 0, kept: 0 }
    for (const f of [told, counted, put]) f.mockClear()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('fetch', async (input: string, init?: RequestInit) => {
      const body = init?.body ? (JSON.parse(init.body as string) as { rev: number; rules: QuietRule[] }) : null
      if (input === '/api/models') return Response.json({ state: running ? 'running' : 'not-running', version: null, checked: 0, roles: [{ role: 'summary', model: 'gemma4-e4b-q4', title: null, available, loaded: false }] })
      if (input === '/api/quiet-rules/suggest') {
        told(body)
        await hold
        return Response.json(suggestion, { status })
      }
      if (input === '/api/quiet-rules/change') {
        counted(body)
        return change ? Response.json(change) : Response.json({ error: 'Something went wrong in Mail.' }, { status: 500 })
      }
      if (threads && input.startsWith('/api/threads?ids=')) return Response.json(threads(decodeURIComponent(input.split('=')[1]!).split(',')))
      if (input !== '/api/quiet-rules') return new Response('{}', { status: 503 })
      if (init?.method !== 'PUT') return Response.json(kept)
      put(body)
      if (refuse) return Response.json(kept, { status: 409 })
      kept = { rev: kept.rev + 1, rules: body!.rules }
      if (lose) {
        lose = false
        throw new TypeError('Failed to fetch')
      }
      return Response.json(kept)
    })
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllEnvs()
    vi.unstubAllGlobals()
    vi.resetModules()
  })

  const tell = async (said: string) => {
    fireEvent.click(await screen.findByRole('button', { name: 'Tell Mail what’s wrong…' }))
    const sheet = await screen.findByRole('dialog', { name: 'Tell Mail what’s wrong' })
    fireEvent.change(within(sheet).getByLabelText('What should Quiet do instead?'), { target: { value: said } })
    fireEvent.click(within(sheet).getByRole('button', { name: 'Suggest a rule' }))
    return sheet
  }
  const check = () => screen.findByRole('dialog', { name: 'Check the suggested rule' })
  const press = (sheet: HTMLElement, name: string) => fireEvent.click(within(sheet).getByRole('button', { name }))
  const quiet = () => store.allThreads().filter(t => t.quiet).map(t => t.id)

  it('shows the rule suggested, says to check it, and makes it on a yes', async () => {
    await start()
    await tell(' I need the receipts ')
    const sheet = await check()
    expect(told).toHaveBeenCalledWith({ threads: ['q'], said: 'I need the receipts' })
    expect(sheet.textContent).toContain('Gemma 4 E4B suggested this from your words. It can be wrong, so check it')
    expect(sheet.textContent).toContain('1 conversation in Quiet will move to the Inbox, and later mail that matches will go there too. Gmail changes too')
    expect(within(sheet).getByLabelText<HTMLInputElement>('From').value).toBe(shop)
    expect(within(sheet).getByLabelText<HTMLInputElement>('Subject has').value).toBe('receipt')
    expect(put).not.toHaveBeenCalled()
    press(sheet, 'Always keep in Inbox')
    expect(await screen.findByText('Mail that matches your rule stays in your Inbox.')).toBeTruthy()
    expect(put.mock.calls[0]![0]).toMatchObject({ rev: 3, rules: [{ from: shop, subject: 'receipt', gmail: true, suggestedBy: 'Gemma 4 E4B' }] })
    // The one open doesn't match: it stays, and stays chosen.
    expect(quiet()).toEqual(['q'])
    expect(document.getElementById('row-q')!.getAttribute('aria-selected')).toBe('true')
    fireEvent.click(screen.getByRole('button', { name: 'Undo' }))
    await waitFor(() => expect(kept.rules).toEqual([]))
  })

  it('makes nothing on Cancel, of the words or of the rule', async () => {
    await start()
    press(await tell('receipts'), 'Cancel')
    await waitFor(() => expect(screen.queryByRole('dialog', { name: /Tell Mail|Check/ })).toBeNull())
    await tell('receipts')
    press(await check(), 'Cancel')
    await waitFor(() => expect(screen.queryByRole('dialog', { name: /Tell Mail|Check/ })).toBeNull())
    expect(put).not.toHaveBeenCalled()
    expect(quiet()).toEqual(['q', 'r'])
  })

  it('cancelled while the model reads, its answer opens nothing', async () => {
    let go = () => {}
    hold = new Promise(r => (go = r))
    await start()
    const sheet = await tell('receipts')
    await within(sheet).findByText('Gemma 4 E4B is reading…')
    press(sheet, 'Cancel')
    go()
    await act(async () => { await new Promise(r => setTimeout(r, 20)) })
    expect(screen.queryByRole('dialog', { name: /Tell Mail|Check/ })).toBeNull()
  })

  it('edited, it is counted and asked about again before it is made', async () => {
    await start()
    await tell('receipts')
    const sheet = await check()
    fireEvent.change(within(sheet).getByLabelText('Subject has'), { target: { value: '' } })
    expect(sheet.textContent).not.toContain('will move to the Inbox')
    change = { moves: 0, back: 0, kept: 0 }
    press(sheet, 'Check again')
    await waitFor(() => expect(sheet.textContent).toContain('Later mail that matches will go to the Inbox.'))
    expect(put).not.toHaveBeenCalled()
    press(sheet, 'Always keep in Inbox')
    await waitFor(() => expect(put.mock.calls[0]?.[0]).toMatchObject({ rules: [{ from: shop, subject: '' }] }))
  })

  it('makes a rule for each kind named, but one left empty', async () => {
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: 'receipt' }, { from: shop, subject: 'arrivals' }], model: 'Gemma 4 E4B' }
    await start()
    await tell('receipts and arrivals')
    const sheet = await check()
    expect(counted.mock.calls[0]![0]).toMatchObject({ rules: [{ subject: 'receipt' }, { subject: 'arrivals' }] })
    fireEvent.change(within(sheet).getByLabelText('Subject has'), { target: { value: ' ' } })
    press(sheet, 'Check again')
    await waitFor(() => within(sheet).getByRole('button', { name: 'Always keep in Inbox' }))
    press(sheet, 'Always keep in Inbox')
    await waitFor(() => expect(put).toHaveBeenCalled())
    expect((put.mock.calls[0]![0] as typeof kept).rules.map(r => r.subject)).toEqual(['arrivals'])
  })

  it('makes the rules asked for once, when they were kept but the answer to that was lost', async () => {
    lose = true
    await start()
    await tell('receipts')
    const sheet = await check()
    press(sheet, 'Always keep in Inbox')
    await within(sheet).findByText('Mail couldn’t reach its service.')
    // What is kept is read again, with the rule in it.
    await act(async () => { await new Promise(r => setTimeout(r, 20)) })
    press(sheet, 'Check again')
    await waitFor(() => within(sheet).getByRole('button', { name: 'Always keep in Inbox' }))
    expect(counted.mock.lastCall![0]).toMatchObject({ rules: [{ from: shop, subject: 'receipt' }] })
    expect((counted.mock.lastCall![0] as typeof kept).rules).toHaveLength(1)
    press(sheet, 'Always keep in Inbox')
    await waitFor(() => expect(kept.rev).toBe(5))
    expect(kept.rules.map(r => r.subject)).toEqual(['receipt'])
  })

  it('takes back all it made with one Undo, and no other rule', async () => {
    kept = { rev: 3, rules: [{ id: 'a', from: 'tess@example.org', subject: '', madeAt: 1, gmail: true }] }
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: 'receipt' }, { from: shop, subject: 'arrivals' }], model: 'Gemma 4 E4B' }
    await start()
    await tell('receipts and arrivals')
    press(await check(), 'Always keep in Inbox')
    await waitFor(() => expect(kept.rules.map(r => r.subject)).toEqual(['', 'receipt', 'arrivals']))
    expect(quiet()).toEqual([])
    fireEvent.click(await screen.findByRole('button', { name: 'Undo' }))
    await waitFor(() => expect(kept.rules.map(r => r.id)).toEqual(['a']))
  })

  it.each([
    ['which', 'Which mail from The Shop do you want in the Inbox?'],
    ['stay', 'It stays in Quiet'],
    ['others', 'about mail from The Shop'],
    ['else', 'Mail can only make a rule here'],
  ])('answers %s in the sheet, where more can be said', async (answer, words) => {
    suggestion = { answer, rules: [], model: 'Gemma 4 E4B' }
    await start()
    const sheet = await tell('hm')
    await waitFor(() => expect(sheet.textContent).toContain(words))
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: '' }], model: 'Gemma 4 E4B' }
    press(sheet, 'Suggest a rule')
    await check()
  })

  it('says why, when the model can’t answer or the rule can’t be kept', async () => {
    status = 503
    suggestion = { error: 'Fornax4j is busy: another app has it' }
    await start()
    const sheet = await tell('receipts')
    await within(sheet).findByText('Fornax4j is busy: another app has it')
    status = 200
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: 'receipt' }], model: 'Gemma 4 E4B' }
    refuse = true
    press(sheet, 'Suggest a rule')
    const rule = await check()
    press(rule, 'Always keep in Inbox')
    await within(rule).findByText('Your rules were changed in another window. Try again.')
    expect(quiet()).toEqual(['q', 'r'])
  })

  it('says why, when what the rule would change can’t be counted, and shows no rule', async () => {
    change = null
    await start()
    const sheet = await tell('receipts')
    await within(sheet).findByText('Something went wrong in Mail.')
    expect(screen.queryByRole('dialog', { name: 'Check the suggested rule' })).toBeNull()
  })

  it('makes no second rule of one there is, but those that are new', async () => {
    kept = { rev: 3, rules: [{ id: 'a', from: shop, subject: 'Receipt', madeAt: 1, gmail: true }] }
    await start()
    const sheet = await tell('receipts')
    await within(sheet).findByText('There is a rule for that already, in Settings › Quiet.')
    suggestion = { answer: 'rule', rules: [{ from: shop, subject: 'receipt' }, { from: shop, subject: 'arrivals' }], model: 'Gemma 4 E4B' }
    press(sheet, 'Suggest a rule')
    expect(within(await check()).getByLabelText<HTMLInputElement>('Subject has').value).toBe('arrivals')
  })

  it('pressed twice, asks the model once', async () => {
    let go = () => {}
    hold = new Promise(r => (go = r))
    await start()
    const sheet = await tell('receipts')
    fireEvent.submit(sheet.querySelector('form')!)
    go()
    await check()
    expect(told).toHaveBeenCalledTimes(1)
  })

  it('leaves a conversation where the service has it, where its newest subject isn’t the one shown', async () => {
    // The service sorts by the newest message's subject; the list shows the first's.
    threads = ids => ({ me: 'me@example.com', next: null, threads: ids.map(id => ({ id, account: 'me@example.com', subject: 'Your receipt', mailbox: 'inbox', quiet: 'newsletter', quietFrom: { email: shop, name: 'The Shop' }, unread: false, flagged: false, hasAttachments: false, messageCount: 1, latest: { id: `${id}:1`, from: { email: shop, name: 'The Shop' }, to: [], at: '2026-12-14T02:00:00.000Z', snippet: '' }, messages: [] })) })
    await start()
    await tell('receipts')
    press(await check(), 'Always keep in Inbox')
    await waitFor(() => expect(put).toHaveBeenCalled())
    await waitFor(() => expect(quiet()).toEqual(['q', 'r']))
    await screen.findByText('Mail that matches your rule stays in your Inbox.')
    await act(async () => { await new Promise(r => setTimeout(r, 20)) })
    expect(quiet()).toEqual(['q', 'r'])
  })

  it('goes from the bar with the next conversation, once the model is gone', async () => {
    await start()
    await screen.findByRole('button', { name: 'Tell Mail what’s wrong…' })
    running = false
    fireEvent.click(document.getElementById('row-r')!)
    await waitFor(() => expect(screen.queryByRole('button', { name: 'Tell Mail what’s wrong…' })).toBeNull())
    expect(screen.getByRole('button', { name: 'Always keep in Inbox…' })).toBeTruthy()
  })

  it('isn’t offered where the model isn’t downloaded', async () => {
    available = false
    await start()
    await act(async () => { await new Promise(r => setTimeout(r, 20)) })
    expect(screen.queryByRole('button', { name: 'Tell Mail what’s wrong…' })).toBeNull()
  })

  it('says nothing to the model without words', async () => {
    await start()
    const sheet = await tell(' ')
    await within(sheet).findByText('Say what is wrong first.')
    expect(told).not.toHaveBeenCalled()
  })

  it('isn’t offered with no model to read the words', async () => {
    running = false
    await start()
    await act(async () => { await new Promise(r => setTimeout(r, 20)) })
    expect(screen.queryByRole('button', { name: 'Tell Mail what’s wrong…' })).toBeNull()
  })
})

describe('Tell Mail what’s wrong, in the made-up mail', () => {
  afterEach(cleanup)

  it('makes a rule of the subject’s words that are said, with nothing said of Gmail, and asks back without any', async () => {
    const { App, desk } = await import('./app')
    const { allThreads } = await import('./store')
    render(<App />)
    act(() => desk.focus('mail'))
    fireEvent.click(within(screen.getByRole('navigation', { name: 'Mailboxes' })).getByRole('button', { name: /^Quiet/ }))
    const row = await waitFor(() => document.querySelector<HTMLElement>('.list-pane [role="option"]')!)
    fireEvent.click(row)
    const thread = allThreads().find(t => `row-${t.id}` === row.id)!
    fireEvent.click(await screen.findByRole('button', { name: 'Tell Mail what’s wrong…' }))
    const sheet = await screen.findByRole('dialog', { name: 'Tell Mail what’s wrong' })
    const say = (said: string) => {
      fireEvent.change(within(sheet).getByLabelText('What should Quiet do instead?'), { target: { value: said } })
      fireEvent.click(within(sheet).getByRole('button', { name: 'Suggest a rule' }))
    }
    say('hm')
    await waitFor(() => expect(sheet.textContent).toContain('do you want in the Inbox?'))
    const word = thread.subject.split(/[^\p{L}]+/u).find(w => w.length > 4)!
    say(`the ${word} please`)
    const rule = await screen.findByRole('dialog', { name: 'Check the suggested rule' })
    expect(rule.textContent).not.toContain('Gmail')
    fireEvent.click(within(rule).getByRole('button', { name: 'Always keep in Inbox' }))
    await waitFor(() => expect(allThreads().find(t => t.id === thread.id)!.quiet).toBeUndefined())
    // Settings › Quiet, the rules' one home, says where it came from.
    fireEvent.keyDown(document.body, { key: ',', code: 'Comma', ctrlKey: true })
    const places = screen.getByRole('navigation', { name: 'Mailboxes' })
    fireEvent.click(await waitFor(() => screen.getAllByRole('button', { name: 'Quiet' }).find(b => !places.contains(b)) ?? Promise.reject(new Error('no Quiet in Settings'))))
    expect((await screen.findByRole('list', { name: 'Rules' })).textContent).toMatch(/Made on .*, suggested by .+ from your words/)
  })
})
