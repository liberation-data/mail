// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { App, desk } from './app'
import type { ThreadJson } from './source'

/* Smart mailboxes (#7): searches kept as mailboxes, in the app's own window. */

const places = () => screen.getByRole('navigation', { name: 'Mailboxes' })
const place = (name: RegExp) => within(places()).getByRole('button', { name })
const section = () => places().querySelector('[data-section="searches"]')
const named = () => [...(section()?.querySelectorAll('.desk-sidebar-label') ?? [])].map(x => x.textContent)
const field = (name: string) => screen.getByLabelText<HTMLInputElement>(name)
const type = (name: string, value: string) => fireEvent.change(field(name), { target: { value } })
const press = (name: string | RegExp) => fireEvent.click(screen.getByRole('button', { name }))
const titles = () => screen.queryAllByRole('heading', { level: 2 }).map(h => h.textContent)
const menu = (of: RegExp, item: string) => {
  fireEvent.contextMenu(place(of))
  fireEvent.click(screen.getByRole('menuitem', { name: item }))
}
/** Saves the search [words] as a smart mailbox called [name]. */
const keep = async (words: string, name: string) => {
  type('Search mail', words)
  press('Save as smart mailbox…')
  await waitFor(() => expect(field('Search').value).toBe(words))
  type('Name', name)
  press('Save')
  await waitFor(() => expect(named()).toContain(name))
}

describe('smart mailboxes, in the made-up mail', () => {
  beforeEach(async () => {
    render(<App />)
    act(() => desk.focus('mail'))
    await waitFor(() => expect(field('Search mail')).toBeTruthy())
  })
  afterEach(async () => {
    for (const item of [...(section()?.querySelectorAll<HTMLElement>('[data-item]') ?? [])]) {
      fireEvent.contextMenu(item)
      fireEvent.click(screen.getByRole('menuitem', { name: 'Delete' }))
      await waitFor(() => expect(item.isConnected).toBe(false))
    }
    cleanup()
  })

  it('a search saved opens as a mailbox: named, the search field empty, newest first, its unread counted', async () => {
    expect(section()).toBeNull()
    type('Search mail', 'has photos')
    const found = screen.getAllByRole('option').length
    press('Save as smart mailbox…')
    // Named after its words until it is given a name.
    await waitFor(() => expect(field('Name').value).toBe('Has photos'))
    press('Save')
    await waitFor(() => expect(named()).toEqual(['Has photos']))
    expect(place(/^Has photos/).getAttribute('aria-current')).toBe('page')
    expect(field('Search mail').value).toBe('')
    // The button it came from went with the search: the keyboard is on the mailbox made.
    await waitFor(() => expect(document.activeElement).toBe(place(/^Has photos/)))
    expect(titles().some(t => t?.startsWith('Has photos'))).toBe(true)
    expect(screen.queryByText('Top hits')).toBeNull()
    expect(screen.getAllByRole('option').length).toBe(found)
    // Typing searches all mail, and clearing it comes back.
    type('Search mail', 'saturday')
    expect(titles().some(t => t?.startsWith('All mail'))).toBe(true)
    type('Search mail', '')
    expect(titles().some(t => t?.startsWith('Has photos'))).toBe(true)
    fireEvent.click(place(/^Inbox/))
    expect(titles().some(t => t?.startsWith('Inbox'))).toBe(true)
  })

  it('without words or a name nothing is kept, and it says why', async () => {
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^New smart mailbox/ }))
    await waitFor(() => expect(field('Search').value).toBe(''))
    press('Save')
    expect(screen.getByText('Say what belongs in it, as you would in search.')).toBeTruthy()
    expect(screen.getByText('Give it a name.')).toBeTruthy()
    expect(document.activeElement).toBe(field('Search'))
    type('Search', 'unread from tess')
    expect(field('Name').value).toBe('Unread from tess')
    press('Cancel')
    await waitFor(() => expect(section()).toBeNull())
  })

  it('is renamed, moved, deleted, and put back where it was', async () => {
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    await keep('unread', 'New')
    expect(named()).toEqual(['Photos', 'To do', 'New'])
    menu(/^New\b(?! message)/, 'Move up')
    await waitFor(() => expect(named()).toEqual(['Photos', 'New', 'To do']))
    menu(/^Photos/, 'Edit…')
    await waitFor(() => expect(field('Name').value).toBe('Photos'))
    type('Name', 'Pictures')
    press('Save')
    await waitFor(() => expect(named()).toEqual(['Pictures', 'New', 'To do']))
    fireEvent.click(place(/^Pictures/))
    menu(/^Pictures/, 'Delete')
    await waitFor(() => expect(named()).toEqual(['New', 'To do']))
    expect(place(/^Inbox/).getAttribute('aria-current')).toBe('page')
    press('Undo')
    await waitFor(() => expect(named()).toEqual(['Pictures', 'New', 'To do']))
  })

  it('from the keyboard: its menu opens at it and gives the focus back, and one deleted passes it on', async () => {
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    const item = place(/^To do/)
    item.getBoundingClientRect = () => new DOMRect(20, 300, 150, 28)
    item.focus()
    fireEvent.keyDown(item, { key: 'F10', shiftKey: true })
    expect(screen.getByRole('menu', { name: 'Smart mailbox actions' }).style.top).toBe('324px')
    // At the end of the list: shown, and off.
    expect(screen.getByRole('menuitem', { name: 'Move down' }).getAttribute('aria-disabled')).toBe('true')
    fireEvent.keyDown(screen.getByRole('menu', { name: 'Smart mailbox actions' }), { key: 'Escape' })
    expect(document.activeElement).toBe(item)
    // Edited from it, the sheet starts in its first field and gives the focus back.
    menu(/^To do/, 'Edit…')
    await waitFor(() => expect(document.activeElement).toBe(field('Search')))
    press('Cancel')
    await waitFor(() => expect(document.activeElement).toBe(item))
    menu(/^Photos/, 'Delete')
    expect(document.activeElement).toBe(item)
    menu(/^To do/, 'Delete')
    expect(document.activeElement).toBe(place(/^Inbox/))
    await waitFor(() => expect(section()).toBeNull())
  })

  it('the File menu edits, moves and deletes the one open, and is off with none', async () => {
    const file = (name: string) => {
      fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
      return screen.getByRole('menuitem', { name })
    }
    expect(file('Delete smart mailbox').getAttribute('aria-disabled')).toBe('true')
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    await keep('has photos', 'Photos')
    await keep('flagged', 'To do')
    fireEvent.click(file('Move smart mailbox up'))
    await waitFor(() => expect(named()).toEqual(['To do', 'Photos']))
    fireEvent.click(file('Move smart mailbox down'))
    await waitFor(() => expect(named()).toEqual(['Photos', 'To do']))
    fireEvent.click(file('Edit smart mailbox…'))
    await waitFor(() => expect(field('Name').value).toBe('To do'))
    press('Cancel')
    fireEvent.click(file('Delete smart mailbox'))
    await waitFor(() => expect(named()).toEqual(['Photos']))
  })
})

const ADA = 'ada@example.org'
const thread = (n: number, unread = false): ThreadJson => {
  const from = { email: `shop${n}@example.com`, name: `Shop ${n}` }
  const id = `gmail:${ADA}:t:${n}`
  const at = new Date(Date.UTC(2026, 11, 19, 8) - n * 60_000).toISOString()
  return {
    id, subject: `Receipt ${n}`, mailbox: 'archive', quiet: null, unread, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: id,
    latest: { id: `${id}:m`, from, to: [{ email: ADA, name: null }], at, snippet: 'A receipt' },
    messages: [{ id: `${id}:m`, from, to: [{ email: ADA, name: null }], cc: [], at, snippet: 'A receipt', subject: `Receipt ${n}`, hasAttachments: false }],
  } as ThreadJson
}

describe('smart mailboxes, with the service', () => {
  let kept = { rev: 0, mailboxes: [] as { id: string; name: string; words: string }[] }
  let found: ThreadJson[] = []
  let asked: string[] = []
  let events: Record<string, (e: { data: string }) => void> = {}
  let refuse = false
  let stop = () => {}
  const start = async () => {
    vi.resetModules()
    const { connectEvents, loadFromService } = await import('./source')
    const app = await import('./app')
    render(<app.App />)
    await act(async () => void (await loadFromService()))
    stop = connectEvents()
    await act(() => new Promise(r => setTimeout(r, 30)))
  }
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    kept = { rev: 3, mailboxes: [{ id: 'r', name: 'Receipts', words: 'receipt' }] }
    found = [thread(2), thread(1, true)]
    asked = []
    events = {}
    refuse = false
    vi.stubGlobal('EventSource', class { addEventListener(name: string, l: (e: { data: string }) => void) { events[name] = l } close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: [], next: null, total: 0, totals: {} })
      if (url === '/api/drafts') return Response.json({ drafts: [] })
      if (url === '/api/smart-mailboxes') {
        if (init?.method !== 'PUT') return Response.json(kept)
        const body = JSON.parse(init.body as string) as typeof kept
        if (refuse || body.rev !== kept.rev) return Response.json(kept, { status: 409 })
        kept = { rev: kept.rev + 1, mailboxes: body.mailboxes }
        return Response.json(kept)
      }
      if (url.startsWith('/api/search?')) {
        const those = url.includes('unread=1') ? found.filter(t => t.unread) : found
        return Response.json(url.includes('count=1') ? { query: 'receipt', count: those.length, more: false } : { query: 'receipt', hits: those.map((t, i) => ({ thread: t, score: 9 - i, messageId: t.latest!.id, passage: null, from: null, at: null, files: null })), next: null })
      }
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    stop()
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const rows = () => screen.queryAllByRole('option').map(r => /Receipt \d/.exec(r.textContent ?? '')?.[0])

  it('asks for it newest first, shows the service’s unread count, and opens there the next time', async () => {
    await start()
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts1'))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    expect(asked.some(a => a.startsWith('GET /api/search?q=receipt&') && a.includes('order=newest'))).toBe(true)
    expect(JSON.parse(localStorage.getItem('mail.whereLeft')!)).toMatchObject({ place: 'smart:r' })
    stop()
    cleanup()
    await start()
    await waitFor(() => expect(place(/^Receipts/).getAttribute('aria-current')).toBe('page'))
  })

  it('mail that comes and matches appears in it by itself, and is counted', async () => {
    await start()
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts1'))
    fireEvent.click(place(/^Receipts/))
    await waitFor(() => expect(rows()).toEqual(['Receipt 1', 'Receipt 2']))
    found = [thread(0, true), ...found]
    act(() => events['threads']!({ data: JSON.stringify({ kind: 'mail', ids: [thread(0).id] }) }))
    await waitFor(() => expect(rows()).toEqual(['Receipt 0', 'Receipt 1', 'Receipt 2']), { timeout: 5000 })
    await waitFor(() => expect(place(/^Receipts/).textContent).toBe('Receipts2'), { timeout: 5000 })
  })

  it('a change over another window’s is refused, said so, and shows what is kept', async () => {
    await start()
    await waitFor(() => expect(named()).toEqual(['Receipts']))
    refuse = true
    menu(/^Receipts/, 'Delete')
    await waitFor(() => expect(screen.getByText(/changed in another window/)).toBeTruthy())
    await waitFor(() => expect(named()).toEqual(['Receipts']), { timeout: 4000 })
  })
})
