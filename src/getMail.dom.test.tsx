// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { NotChecked } from './getMail'

/* Get new mail (#75), in the app's own menu bar, against a made-up service. */

describe('Get new mail', () => {
  let accounts: { email: string; state: string }[]
  let asked: ((failed: NotChecked[] | 'down') => void)[]
  let keyring: string | undefined
  beforeEach(() => {
    vi.resetModules()
    keyring = undefined
    accounts = [{ email: 'ada@example.org', state: 'signed-in' }]
    asked = []
    vi.stubGlobal('mailNative', { platform: 'linux' })
    vi.stubGlobal('EventSource', undefined)
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts') return Response.json({ accounts: accounts.map(a => ({ id: `gmail:${a.email}`, name: null, ...a })), canSignIn: true, signIn: null, keyring })
      if (url === '/api/keyring/unlock' && init?.method === 'POST') return Response.json({})
      if (url === '/api/sync' && init?.method === 'POST')
        return new Promise<Response>((done, fail) => asked.push(f => (f === 'down' ? fail(new Error('no service')) : done(Response.json({ failed: f })))))
      return new Response('{}', { status: 503 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  const open = async (source: 'service' | 'fake' = 'service') => {
    vi.stubEnv('VITE_MAIL_SOURCE', source)
    const { App } = await import('./app')
    render(<App />)
    await act(async () => {})
  }
  const item = () => {
    if (!screen.queryByRole('menuitem', { name: /^Get new mail/ })) fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    return screen.getByRole('menuitem', { name: /^Get new mail/ })
  }
  const dimmed = () => item().getAttribute('aria-disabled') === 'true' || item().hasAttribute('disabled')
  const press = () => fireEvent.keyDown(document.body, { key: 'N', code: 'KeyN', ctrlKey: true, shiftKey: true })

  it('is by New message, with Apple Mail’s key; checks once however often it is pressed, and says nothing when all is well', async () => {
    await open()
    expect(item().textContent).toBe('Get new mailCtrl+Shift+N')
    expect(item().previousElementSibling?.textContent).toMatch(/^New message/)
    expect(dimmed()).toBe(false)
    fireEvent.click(item())
    expect(screen.getByText('Checking for new mail…')).toBeTruthy()
    expect(dimmed()).toBe(true)
    press()
    press()
    expect(asked).toHaveLength(1)
    asked[0]!([])
    await waitFor(() => expect(screen.queryByText('Checking for new mail…')).toBeNull())
    expect(screen.queryByText(/ada@example\.org|couldn’t check/)).toBeNull()
    press()
    expect(asked).toHaveLength(2)
  })

  it('names an account it couldn’t check, with what to do, in the one message', async () => {
    await open()
    press()
    asked[0]!([{ account: 'ada@example.org', problem: 'unreachable' }])
    await waitFor(() => expect(screen.getByText('Mail couldn’t reach the server for ada@example.org. Check your internet connection.')).toBeTruthy())
    expect(screen.queryByText('Checking for new mail…')).toBeNull()
    expect(screen.queryByRole('button', { name: 'Settings…' })).toBeNull()
  })

  it('one that needs signing in opens Settings from the message', async () => {
    await open()
    press()
    asked[0]!([{ account: 'ada@example.org', problem: 'sign-in' }])
    fireEvent.click(await screen.findByRole('button', { name: 'Settings…' }))
    await waitFor(() => expect(document.querySelector('[data-desk-window="settings"]')?.textContent).toContain('ada@example.org'))
  })

  it('with the keyring locked says so once for every account, with Unlock, as the line in the window does', async () => {
    accounts = [{ email: 'ada@example.org', state: 'signed-in' }, { email: 'bob@example.org', state: 'signed-in' }]
    keyring = 'locked'
    await open()
    const line = () => document.querySelector('.keyring-notice')
    expect(line()?.textContent).toBe('Your keyring is locked. Unlock it to get new mail.Unlock')
    press()
    asked[0]!([{ account: 'ada@example.org', problem: 'locked' }, { account: 'bob@example.org', problem: 'locked' }])
    // The message's own, beside the line's.
    const inToast = () => screen.queryAllByRole('button', { name: 'Unlock' }).filter(b => !b.closest('.keyring-notice'))
    await waitFor(() => expect(inToast()).toHaveLength(1))
    expect(screen.getAllByText('Your keyring is locked. Unlock it to get new mail.')).toHaveLength(2)
    const unlocks = () => vi.mocked(fetch).mock.calls.filter(([url]) => url === '/api/keyring/unlock').length
    fireEvent.click(inToast()[0]!)
    await waitFor(() => expect(unlocks()).toBe(1))
    expect(screen.queryByRole('button', { name: 'Settings…' })).toBeNull()
    // Unlocked, the line goes: the service says so with an accounts event.
    keyring = 'open'
    const { refreshAccounts } = await import('./accounts')
    await act(async () => void (await refreshAccounts()))
    expect(line()).toBeNull()
  })

  it('an account turned away that then works is asked about again, so it is back in From', async () => {
    accounts = [{ email: 'ada@example.org', state: 'refused' }]
    await open()
    const listed = () => vi.mocked(fetch).mock.calls.filter(([url]) => url === '/api/accounts').length
    const before = listed()
    press()
    asked[0]!([])
    await waitFor(() => expect(listed()).toBe(before + 1))
  })

  it('says so when Mail’s own service doesn’t answer', async () => {
    await open()
    press()
    asked[0]!('down')
    await waitFor(() => expect(screen.getByText(/^Mail couldn’t check for new mail\./)).toBeTruthy())
    expect(dimmed()).toBe(false)
  })

  it('is not there with no account signed in, and dimmed with the made-up mail; the key then does nothing', async () => {
    accounts = [{ email: 'ada@example.org', state: 'signed-out' }]
    await open()
    expect(screen.queryByRole('menuitem', { name: 'File' })).toBeNull()
    press()
    cleanup()
    vi.resetModules()
    await open('fake')
    expect(dimmed()).toBe(true)
    press()
    expect(asked).toHaveLength(0)
  })

  /** A trackpad's steps on the message list, two fingers going down, as Chromium gives them. */
  const pull = (by: number) => {
    const list = screen.getByRole('listbox')
    for (let y = 0; y < by; y += 10) fireEvent.wheel(list, { deltaY: -10 })
    return list
  }
  const withMail = async () => {
    await open()
    const { mergeThreads } = await import('./store')
    const { THREADS } = await import('./data')
    await act(async () => void mergeThreads(THREADS.filter(t => t.mailbox === 'inbox').slice(0, 3).map(t => ({ ...t, account: 'ada@example.org' })), []))
  }
  const spinner = () => screen.queryAllByRole('status').filter(s => s.textContent === 'Checking for new mail')

  it('is the same by pulling the message list down (#749): the spinner above it says so, not the message, and the menu waits for it', async () => {
    await withMail()
    pull(100)
    expect(asked).toHaveLength(0)
    pull(40)
    expect(asked).toHaveLength(1)
    expect(spinner()).toHaveLength(1)
    expect(screen.queryByText('Checking for new mail…')).toBeNull()
    expect(dimmed()).toBe(true)
    press()
    expect(asked).toHaveLength(1)
    asked[0]!([])
    await waitFor(() => expect(spinner()).toHaveLength(0))
    // Opened again: a menu shows what it did as it opened.
    fireEvent.click(screen.getByRole('menuitem', { name: 'File' }))
    expect(dimmed()).toBe(false)
  })

  it('pulled, says what went wrong as the menu’s does, and takes that away as it is pulled again', async () => {
    await withMail()
    pull(150)
    asked[0]!([{ account: 'ada@example.org', problem: 'unreachable' }])
    const wrong = () => screen.queryByText('Mail couldn’t reach the server for ada@example.org. Check your internet connection.')
    await waitFor(() => expect(wrong()).toBeTruthy())
    // The pull's run is over.
    await act(() => new Promise(done => setTimeout(done, 300)))
    pull(150)
    expect(asked).toHaveLength(2)
    await waitFor(() => expect(wrong()).toBeNull())
  })

  it('pulled while the menu’s check goes on, asks nothing more', async () => {
    await withMail()
    press()
    pull(150)
    expect(asked).toHaveLength(1)
    expect(spinner()).toHaveLength(0)
  })

  it('is one check for every window, over though the window pulled is closed, and what went wrong still said', async () => {
    await withMail()
    const { desk } = await import('./app')
    let second = ''
    await act(async () => void (second = desk.openInstance('mail', { route: 'search:Tess' })))
    const listIn = (id: string) => document.querySelector(`[data-desk-window="${id}"] [role="listbox"]`)
    await waitFor(() => expect(listIn(second)).toBeTruthy())
    const pullIn = (id: string) => {
      for (let i = 0; i < 15; i++) fireEvent.wheel(listIn(id)!, { deltaY: -10 })
    }
    pullIn(second)
    pullIn('mail')
    expect(asked).toHaveLength(1)
    await act(async () => desk.close(second))
    expect(listIn(second)).toBeNull()
    expect(dimmed()).toBe(true)
    asked[0]!('down')
    await waitFor(() => expect(screen.getByText(/^Mail couldn’t check for new mail\./)).toBeTruthy())
    // The other list’s pull, turned away, is over.
    await act(() => new Promise(done => setTimeout(done, 300)))
    pullIn('mail')
    expect(asked).toHaveLength(2)
  })

  it('with the made-up mail a list can’t be pulled', async () => {
    await open('fake')
    const list = pull(150)
    expect(list.hasAttribute('data-desk-pull')).toBe(false)
    expect(asked).toHaveLength(0)
  })

  it('in a browser tab, whose key that is, shows none', async () => {
    vi.stubGlobal('mailNative', undefined)
    await open()
    expect(item().textContent).toBe('Get new mail')
  })
})

describe('what it says', () => {
  it('several accounts are one message, each kind of trouble once', async () => {
    const { notChecked } = await import('./getMail')
    expect(
      notChecked([
        { account: 'ada@example.org', problem: 'unreachable' },
        { account: 'bob@example.org', problem: 'limited' },
        { account: 'cy@example.org', problem: 'unreachable' },
      ]),
    ).toBe(
      'Mail couldn’t reach the server for ada@example.org and cy@example.org. Check your internet connection. bob@example.org can’t be checked again yet, because its provider limits how often. Mail will check by itself in a few minutes.',
    )
  })
})
