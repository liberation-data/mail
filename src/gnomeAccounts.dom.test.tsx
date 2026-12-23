// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { AccountJson, GnomeAccountJson } from './accounts'

/* Settings › Accounts: the accounts in GNOME's Settings, added to Mail (#308), against a made-up service. */

const BO: GnomeAccountJson = { id: 'i1', email: 'bo@example.net', kind: 'imap', service: 'iCloud Mail', inMail: false }
const CY: GnomeAccountJson = { id: 'g1', email: 'cy@example.org', kind: 'google', service: 'Gmail', inMail: false }
const ADA: GnomeAccountJson = { id: 'g2', email: 'ada@example.org', kind: 'google', service: 'Gmail', inMail: true }
const MINE: AccountJson = { id: 'imap:bo@example.net', email: 'bo@example.net', name: null, state: 'signed-in', provider: 'imap', service: 'icloud', gnome: true, contacts: null }

describe('GNOME’s accounts in Settings', () => {
  let gnome: GnomeAccountJson[]
  let accounts: AccountJson[]
  let canSignIn: boolean
  let refuse: string | null
  let added: unknown[]
  const startSignIn = vi.fn(async () => ({ ok: true }))
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    startSignIn.mockClear()
    gnome = [ADA, BO, CY]
    accounts = []
    canSignIn = true
    refuse = null
    added = []
    vi.stubGlobal('mailNative', { startSignIn, accountsChanged() {} })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts/gnome' && init?.method === 'POST') {
        added.push(JSON.parse(init.body as string))
        if (refuse) return Response.json({ error: refuse }, { status: 401 })
        gnome = gnome.map(a => (a.id === 'i1' ? { ...a, inMail: true } : a))
        accounts = [MINE]
        return Response.json(MINE)
      }
      if (url === '/api/accounts/gnome') return Response.json({ accounts: gnome })
      if (url === '/api/accounts') return Response.json({ accounts, canSignIn, signIn: { state: 'waiting' } })
      if (url.startsWith('/api/threads')) return Response.json({ me: '', mine: [], threads: [], next: null, total: 0, totals: {} })
      return Response.json({ ownRepliesRead: true, name: null, drafts: [] })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const open = async () => {
    const { ServiceAccountsSettings } = await import('./accountsView')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
    await screen.findByRole('button', { name: /^Add (an )?account…$|^Use / }).catch(() => null)
  }
  const row = async (email: string) => within((await screen.findByText(email, { selector: 'li *' })).closest('li')!)

  it('an IMAP one is added with one press, and is in Mail then', async () => {
    await open()
    expect((await row('ada@example.org')).getByText('Already in Mail')).toBeTruthy()
    const bo = await row('bo@example.net')
    expect(bo.getByText('iCloud Mail')).toBeTruthy()
    const add = bo.getByRole('button', { name: 'Add bo@example.net' })
    // Pressed twice, it is asked for once.
    fireEvent.click(add)
    fireEvent.click(add)
    await waitFor(async () => expect((await row('bo@example.net')).getByText('Already in Mail')).toBeTruthy())
    expect(added).toEqual([{ id: 'i1' }])
    expect(startSignIn).not.toHaveBeenCalled()
  })

  it('one that can’t be added says why, in its row, and can be tried again', async () => {
    refuse = 'iCloud Mail turned down this password.'
    await open()
    fireEvent.click((await row('bo@example.net')).getByRole('button', { name: 'Add bo@example.net' }))
    await waitFor(async () => expect((await row('bo@example.net')).getByRole('alert').textContent).toBe(refuse))
    expect((await row('bo@example.net')).getByRole('button', { name: 'Add bo@example.net' })).toHaveProperty('disabled', false)
  })

  it('a Google one goes to Google’s page with its address', async () => {
    await open()
    fireEvent.click((await row('cy@example.org')).getByRole('button', { name: 'Add cy@example.org' }))
    await waitFor(() => expect(startSignIn).toHaveBeenCalledWith(null, 'cy@example.org'))
    expect(added).toEqual([])
  })

  it('without a Google sign-in, those aren’t offered; with nothing in GNOME, nothing is shown', async () => {
    canSignIn = false
    await open()
    await row('bo@example.net')
    expect(screen.queryByText('cy@example.org')).toBeNull()
    gnome = []
    // Come back to from GNOME's Settings.
    fireEvent(window, new Event('focus'))
    await waitFor(() => expect(screen.queryByText('From GNOME’s Settings')).toBeNull())
  })

  it('switched off in GNOME, it says where to turn it on, and asks for no password', async () => {
    accounts = [MINE]
    await open()
    await screen.findByRole('button', { name: 'Sign out…' })
    // Switched off there, and the window come back to.
    accounts = [{ ...MINE, state: 'signed-out' }]
    fireEvent(window, new Event('focus'))
    await screen.findByText('This account was removed, or its mail was turned off, in GNOME’s Settings, so no new mail comes in. Turn it on there, under Online Accounts, and Mail will get new mail again.')
    expect(screen.queryByRole('button', { name: 'Sign in again…' })).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Sign out…' }))
    await screen.findByText(/The account’s mail on this computer is removed\. The account stays in GNOME’s Settings, and you can add it to Mail again\.$/)
  })

  it('says which password was turned down', async () => {
    const { signInProblem } = await import('./accounts')
    expect(signInProblem({ ...MINE, state: 'refused' })).toBe('iCloud Mail turned down the password GNOME has, so no new mail comes in. Sign in to it again in GNOME’s Settings, under Online Accounts.')
    expect(signInProblem({ ...MINE, state: 'send-refused' })).toBe('iCloud Mail turned down the password GNOME has for sending. New mail still comes in. Sign in to it again in GNOME’s Settings, under Online Accounts.')
    expect(signInProblem(MINE)).toBeNull()
  })
})
