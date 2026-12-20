// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts: suggesting people from an account's own contacts (#163), against a made-up service. */

describe('an account’s contacts', () => {
  let contacts: { on: boolean; problem: string | null }
  let state: string
  let puts: { url: string; body: unknown }[]
  let refuse: boolean
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    contacts = { on: true, problem: null }
    state = 'signed-in'
    puts = []
    refuse = false
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        puts.push({ url, body: JSON.parse(init.body as string) })
        if (refuse) return Response.json({ error: 'Something went wrong in Mail. Try again in a moment.' }, { status: 500 })
        contacts = { on: (puts.at(-1)!.body as { contacts: boolean }).contacts, problem: null }
        return Response.json({})
      }
      if (url === '/api/accounts')
        return Response.json({
          accounts: [
            { id: 'imap:ada@example.org', email: 'ada@example.org', name: null, state, provider: 'imap', service: 'icloud', contacts },
            { id: 'imap:bo@example.net', email: 'bo@example.net', name: null, state: 'signed-in', provider: 'imap', service: 'other', contacts: null },
          ],
          canSignIn: true,
          signIn: null,
        })
      return Response.json({ ownRepliesRead: true, name: null })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const open = async () => {
    const { ServiceAccountsSettings } = await import('./accountsView')
    render(<ServiceAccountsSettings />)
    return screen.findByRole('switch', { name: /^Suggest people from this account’s contacts/ })
  }

  it('has one switch, on the account that has some, saying what is read and where it stays', async () => {
    const toggle = await open()
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
    expect(document.body.textContent).toContain('Mail reads names, organisations and email addresses from iCloud and keeps them on this computer. It never changes them in iCloud. Turning it off deletes the copy here.')
    fireEvent.click(toggle)
    await waitFor(() => expect(puts).toEqual([{ url: '/api/accounts/imap%3Aada%40example.org', body: { contacts: false } }]))
    await waitFor(() => expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('false'))
  })

  it('goes back when it couldn’t be changed, and says why', async () => {
    const toggle = await open()
    refuse = true
    fireEvent.click(toggle)
    expect((await screen.findByRole('alert')).textContent).toContain('Try again in a moment.')
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
  })

  it('turned down, says so beside it with Sign in again; failing for now, only that it goes on trying', async () => {
    contacts.problem = 'refused'
    await open()
    expect(document.body.textContent).toContain('iCloud didn’t let Mail read this account’s contacts. Sign in again with a new app password. Its mail still works.')
    expect(screen.getByRole('button', { name: 'Sign in again…' })).toBeTruthy()
    contacts = { on: true, problem: 'failing' }
    const { refreshAccounts } = await import('./accounts')
    await refreshAccounts()
    await screen.findByText(/^Mail can’t read this account’s contacts at the moment and will try again later\./)
    expect(screen.queryByRole('button', { name: 'Sign in again…' })).toBeNull()
    // The mail's own trouble is said once, not twice.
    state = 'refused'
    contacts = { on: true, problem: 'refused' }
    await refreshAccounts()
    await screen.findByText(/^iCloud Mail turned down Mail’s password/)
    expect(document.body.textContent).not.toContain('didn’t let Mail read')
  })

  it('signing out says its contacts go too', async () => {
    await open()
    fireEvent.click(screen.getAllByRole('button', { name: 'Sign out…' })[0]!)
    await screen.findByText('Its mail and contacts on this computer are removed, and Mail forgets its password. They stay in iCloud, and come back if you add the account again.')
  })
})
