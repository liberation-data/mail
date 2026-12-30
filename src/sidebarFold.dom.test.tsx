// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, fireEvent, render, screen, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'

/* Each account's mailboxes fold away under its name in the sidebar (#734): on real mail's path, against a made-up service. */

const ADA = 'ada@example.org'
const BOB = 'bob@example.org'
type Made = { id: string; place: string; minute: number; unread?: boolean; account: string }

describe('the sidebar’s account sections fold', () => {
  let mail: Made[]
  let accounts: string[]

  const made = ({ id, place, minute, unread = false, account }: Made): ThreadJson => {
    const at = new Date(Date.UTC(2026, 0, 1, 0, minute)).toISOString()
    const from = { email: 'zoe@example.net', name: 'Zoe' }
    const to = [{ email: account, name: null }]
    return {
      id, subject: `About ${id}`, mailbox: place, quiet: null, unread, flagged: false, hasAttachments: false, messageCount: 1, account, conversation: id,
      latest: { id: `${id}:m`, from, to, at, snippet: 'Hello' },
      messages: [{ id: `${id}:m`, from, to, cc: [], at, snippet: 'Hello', subject: `About ${id}`, hasAttachments: false, first: true }],
    }
  }
  const page = (url: string) => {
    const q = new URL(url, 'http://mail').searchParams
    const shown = mail.filter(t => accounts.includes(t.account))
    const common = { me: accounts[0] ?? null, mine: accounts }
    if (q.has('ids')) return { ...common, threads: shown.filter(t => q.get('ids')!.split(',').includes(t.id)).map(made), next: null }
    const all = shown.filter(t => t.place === q.get('place')).sort((a, b) => b.minute - a.minute)
    return { ...common, threads: all.map(made), next: null, total: all.length, totals: Object.fromEntries(accounts.map(a => [a, all.filter(t => t.account === a).length])) }
  }

  beforeEach(() => {
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    mail = [
      { id: `gmail:${ADA}:t:a1`, place: 'inbox', minute: 90, account: ADA },
      { id: `gmail:${BOB}:t:b1`, place: 'inbox', minute: 80, unread: true, account: BOB },
      { id: `gmail:${BOB}:t:b2`, place: 'inbox', minute: 70, unread: true, account: BOB },
      { id: `gmail:${BOB}:t:b3`, place: 'archive', minute: 60, account: BOB },
    ]
    accounts = [ADA, BOB]
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('EventSource', undefined)
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      if (url === '/api/accounts') return Response.json({ accounts: accounts.map(a => ({ id: `gmail:${a}`, email: a, name: null, state: 'signed-in' })), canSignIn: true, signIn: null })
      if (init?.method === 'DELETE' && url.startsWith('/api/accounts/')) {
        accounts = accounts.filter(a => `/api/accounts/gmail:${a}` !== url)
        return Response.json({ revoked: true })
      }
      if (url === '/api/threads/change') {
        const { threads, unread } = JSON.parse(String(init!.body)) as { threads: string[]; unread?: boolean }
        for (const t of mail) if (threads.includes(t.id) && unread !== undefined) t.unread = unread
        return Response.json({ failed: [] })
      }
      if (url.startsWith('/api/threads?')) return Response.json(page(input))
      if (url.endsWith('/bodies')) return Response.json({ messages: [] })
      if (url.startsWith('/api/search')) return Response.json({ hits: [] })
      return new Response('{}', { status: 404 })
    }))
    vi.spyOn(HTMLElement.prototype, 'scrollIntoView').mockImplementation(() => {})
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    vi.restoreAllMocks()
  })

  const settle = () => act(() => new Promise(r => setTimeout(r, 20)))
  /** Mail started afresh (its modules too), as main.tsx starts it: a restart. */
  const start = async () => {
    cleanup()
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const { replaceThreads } = await import('./store')
    const app = await import('./app')
    replaceThreads([])
    const loading = loadFromService()
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loading))
    await settle()
  }
  const side = () => screen.getByRole('navigation', { name: 'Mailboxes' })
  const section = (id: string) => side().querySelector<HTMLElement>(`[data-section="${id}"]`)!
  const fold = (email: string) => section(`account:${email}`).querySelector<HTMLButtonElement>('button.desk-sidebar-fold')
  const folded = (email: string) => fold(email)!.getAttribute('aria-expanded') === 'false'
  const heading = () => document.querySelector('.list-title h2')?.firstChild?.textContent
  const selected = () => [...document.querySelectorAll<HTMLElement>('[role="option"][data-thread]')].filter(r => r.getAttribute('aria-selected') === 'true').map(r => r.dataset.thread!.split(':').at(-1))

  it('each account’s heading is a disclosure button, open to start; the mailboxes of all accounts and Sorted for you don’t fold', async () => {
    await start()
    for (const email of [ADA, BOB]) {
      expect(fold(email)).not.toBeNull()
      expect(fold(email)!.getAttribute('aria-controls')).toBeTruthy()
      expect(folded(email)).toBe(false)
    }
    expect(section('mailboxes').querySelector('button.desk-sidebar-fold')).toBeNull()
    expect(section('smart').querySelector('button.desk-sidebar-fold')).toBeNull()
    expect(section('mailboxes').querySelector('.desk-sidebar-heading')?.textContent).toBe('Mailboxes')
  })

  it('folding hides that account’s mailboxes and no other’s; unfolding brings them back', async () => {
    await start()
    const inboxes = () => within(side()).queryAllByRole('button', { name: /^Inbox/ }).length
    expect(inboxes()).toBe(3)
    fireEvent.click(fold(BOB)!)
    expect(folded(BOB)).toBe(true)
    expect(folded(ADA)).toBe(false)
    // Folded rows are inert: out of reach of the pointer, the keyboard and a screen reader.
    expect(section(`account:${BOB}`).querySelector('[inert]')).not.toBeNull()
    expect(section(`account:${ADA}`).querySelector('[inert]')).toBeNull()
    fireEvent.click(fold(BOB)!)
    expect(folded(BOB)).toBe(false)
    expect(section(`account:${BOB}`).querySelector('[inert]')).toBeNull()
    expect(inboxes()).toBe(3)
  })

  it('a folded account shows its Inbox’s unread count beside its name, said in words; none when nothing is unread', async () => {
    await start()
    const summary = (email: string) => section(`account:${email}`).querySelector('.desk-sidebar-summary')
    // Open, the count is on its Inbox row, not beside the name.
    expect(summary(BOB)).toBeNull()
    fireEvent.click(fold(BOB)!)
    fireEvent.click(fold(ADA)!)
    const count = within(fold(BOB)!).getByRole('img', { name: '2 unread' })
    expect(count.textContent).toBe('2')
    // Ada's mail is all read: nothing beside her name.
    expect(summary(ADA)).toBeNull()
  })

  it('the count keeps up with mail read while the account is folded', async () => {
    await start()
    fireEvent.click(fold(BOB)!)
    within(fold(BOB)!).getByRole('img', { name: '2 unread' })
    // Read one of Bob's in the Inbox of all accounts.
    fireEvent.click(within(side()).getAllByRole('button', { name: /^Inbox/ })[0]!)
    await settle()
    fireEvent.click(document.querySelector<HTMLElement>(`[data-thread="gmail:${BOB}:t:b1"]`)!)
    await settle()
    within(fold(BOB)!).getByRole('img', { name: '1 unread' })
  })

  it('a fold is remembered per account across a restart', async () => {
    await start()
    fireEvent.click(fold(BOB)!)
    await start()
    expect([folded(ADA), folded(BOB)]).toEqual([false, true])
    fireEvent.click(fold(BOB)!)
    fireEvent.click(fold(ADA)!)
    await start()
    expect([folded(ADA), folded(BOB)]).toEqual([true, false])
  })

  it('folding the account that holds the open mailbox keeps it open, and its heading says it holds it', async () => {
    await start()
    fireEvent.click(within(section(`account:${BOB}`)).getByRole('button', { name: /^Archive/ }))
    await settle()
    fireEvent.click(document.querySelector<HTMLElement>(`[data-thread="gmail:${BOB}:t:b3"]`)!)
    await settle()
    expect([heading(), selected()]).toEqual(['Archive', ['b3']])
    fireEvent.click(fold(BOB)!)
    await settle()
    // The mailbox and the conversation in it stay as they were.
    expect([heading(), selected()]).toEqual(['Archive', ['b3']])
    expect(fold(BOB)!.hasAttribute('data-holds-current')).toBe(true)
    expect(fold(BOB)!.getAttribute('aria-description')).toBe('Holds the chosen place, Archive')
    // Ada's heading doesn't.
    expect(fold(ADA)!.hasAttribute('data-holds-current')).toBe(false)
    // Unfolded, the row itself is marked again.
    fireEvent.click(fold(BOB)!)
    expect(fold(BOB)!.hasAttribute('data-holds-current')).toBe(false)
    expect(within(section(`account:${BOB}`)).getByRole('button', { name: /^Archive/ }).getAttribute('aria-current')).toBeTruthy()
  })

  it('signing out of an account forgets its fold: signed in again, it opens unfolded, as a new account does', async () => {
    await start()
    fireEvent.click(fold(BOB)!)
    fireEvent.click(fold(ADA)!)
    const { signOut } = await import('./accounts')
    await act(async () => void (await signOut(`gmail:${BOB}`)))
    accounts = [ADA, BOB]
    await start()
    expect([folded(ADA), folded(BOB)]).toEqual([true, false])
  })

  it('a folded account stays folded while it holds the open mailbox across a restart', async () => {
    await start()
    fireEvent.click(within(section(`account:${BOB}`)).getByRole('button', { name: /^Archive/ }))
    await settle()
    fireEvent.click(fold(BOB)!)
    await start()
    expect([heading(), folded(BOB)]).toEqual(['Archive', true])
    expect(fold(BOB)!.hasAttribute('data-holds-current')).toBe(true)
  })

  it('with one account there are no account sections, so nothing folds', async () => {
    accounts = [ADA]
    await start()
    expect(side().querySelector('button.desk-sidebar-fold')).toBeNull()
  })
})
