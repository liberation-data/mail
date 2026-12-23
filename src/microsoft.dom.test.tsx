// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts with Mail's Microsoft client (#217): adding a Microsoft account, and its row, against a made-up service. */

describe('Microsoft accounts in Settings', () => {
  let accounts: unknown[]
  let started: (string | undefined)[]
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    accounts = []
    started = []
    ;(globalThis as { mailNative?: unknown }).mailNative = {
      startMicrosoftSignIn: async (again?: string) => {
        started.push(again)
        return { ok: true }
      },
    }
    vi.stubGlobal('fetch', vi.fn(async (url: string) => {
      if (url.endsWith('/drafts')) return Response.json({ notCopied: 0 })
      if (url === '/api/accounts') return Response.json({ accounts, canSignIn: true, canSignInMicrosoft: true, signIn: { state: 'waiting' } })
      return Response.json({ ownRepliesRead: true, name: null })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    delete (globalThis as { mailNative?: unknown }).mailNative
  })
  const open = async () => {
    const { ServiceAccountsSettings } = await import('./accountsView')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
    return screen.findByRole('button', { name: 'Add account…' })
  }

  it('offers Outlook.com or Microsoft 365 under Add account, and says what Mail does with one', async () => {
    fireEvent.click(await open())
    fireEvent.click(await screen.findByRole('menuitem', { name: 'Outlook.com or Microsoft 365' }))
    await waitFor(() => expect(started).toEqual([undefined]))
    await screen.findByText('Finish signing in in your browser. Mail is waiting for Microsoft.')
    expect(document.body.textContent).toContain('Gmail, Outlook.com, Microsoft 365, Zoho Mail, iCloud Mail and other IMAP accounts.')
    expect(document.body.textContent).not.toContain('Microsoft accounts can’t be added yet.')
  })

  it('shows a Microsoft account as Outlook, with a name to send as, and Sign in again through Microsoft', async () => {
    accounts = [{ id: 'microsoft:ada@example.org', email: 'ada@example.org', name: null, state: 'refused', provider: 'microsoft', contacts: null }]
    await open()
    await screen.findByText('Outlook')
    expect(screen.getByRole('switch', { name: 'Use a different name for this account' })).toBeTruthy()
    expect(document.body.textContent).toContain('Sent with the address alone.')
    expect(document.body.textContent).not.toContain('can’t send')
    expect(document.body.textContent).toContain('Microsoft no longer accepts Mail’s sign-in, so no new mail comes in. Sign in again.')
    fireEvent.click(screen.getByRole('button', { name: 'Sign in again…' }))
    await waitFor(() => expect(started).toEqual(['ada@example.org']))
    fireEvent.click(screen.getByRole('button', { name: 'Sign out…' }))
    await screen.findByText('The account’s mail on this computer is removed, and Mail forgets its sign-in. The mail stays in Outlook, and comes back if you sign in again.')
  })
})
