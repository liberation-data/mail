// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* A sign-in that stops working while Mail is open (#82), in the app against a made-up service and desktop app. */

describe('signing in again', () => {
  let state: string
  let account: object
  let openAccounts: () => void
  const accountsChanged = vi.fn()
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    accountsChanged.mockClear()
    state = 'signed-in'
    account = { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null }
    vi.stubGlobal('mailNative', { platform: 'linux', accountsChanged, onOpenAccounts: (l: () => void) => ((openAccounts = l), () => {}) })
    vi.stubGlobal('fetch', vi.fn(async (url: string) => {
      if (url === '/api/accounts') return Response.json({ accounts: [{ ...account, state }], canSignIn: true, signIn: null })
      return new Response('{}', { status: 503 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  const settings = () => document.querySelector('[data-desk-window="settings"]')
  const problem = /^Gmail no longer accepts Mail’s sign-in, so no new mail comes in\. Sign in again\.$/

  it('Open Settings in the app’s dialog leads to the account’s own Sign in again; the event stream shows it, and takes it away once it works', async () => {
    const { App } = await import('./app')
    const { connectEvents } = await import('./source')
    const heard: Record<string, (e: unknown) => void> = {}
    const stop = connectEvents(fetch, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (heard[k] = l), close() {} }) as unknown as EventSource)
    render(<App />)
    await act(async () => {})
    act(() => openAccounts())
    await waitFor(() => expect(settings()?.textContent).toContain('ada@example.org'))
    expect(screen.queryByRole('button', { name: 'Sign in again…' })).toBeNull()

    state = 'refused'
    heard.accounts!({ data: '{"ids":["gmail:ada@example.org"]}' })
    await screen.findByText(problem)
    expect(screen.getByRole('button', { name: 'Sign in again…' })).toBeTruthy()
    expect(accountsChanged).toHaveBeenCalledTimes(1)

    state = 'signed-in'
    heard.accounts!({ data: '{"ids":["gmail:ada@example.org"]}' })
    await waitFor(() => expect(screen.queryByText(problem)).toBeNull())
    expect(screen.queryByRole('button', { name: 'Sign in again…' })).toBeNull()

    // The stream back after a drop: it may have changed meanwhile.
    state = 'refused'
    heard.open!({})
    await screen.findByText(problem)
    stop()
  })

  it('an IMAP account whose servers went with the list of accounts (#837) is asked whose they are first', async () => {
    account = { id: 'imap:bo@example.net', email: 'bo@example.net', name: null, provider: 'imap', service: null }
    state = 'signed-out'
    const { App } = await import('./app')
    render(<App />)
    await act(async () => {})
    act(() => openAccounts())
    await screen.findByText('Mail no longer has this account’s server settings, so no new mail comes in. Sign in again.')
    fireEvent.click(screen.getByRole('button', { name: 'Sign in again…' }))
    fireEvent.click(await screen.findByText('Zoho Mail'))
    const sheet = await screen.findByRole('dialog', { name: 'Sign in to bo@example.net again' })
    expect(sheet.textContent).toContain('Zoho')
    expect(screen.getByRole('group', { name: 'Email address' }).textContent).toContain('bo@example.net')
  })
})
