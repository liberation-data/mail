// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* A sign-in the keyring didn't let go of as its account was signed out of (#843), in Settings › Accounts, against a made-up service. */

describe('an old sign-in left in the keyring', () => {
  const bo = 'Liberation Data Mail|imap:bo@example.net'
  let left: string[]
  let accounts: object[]
  let removes: () => Promise<Response> | Response
  const asked = vi.fn()
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    asked.mockClear()
    left = [bo]
    accounts = []
    vi.stubGlobal('mailNative', { platform: 'darwin' })
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts') return Response.json({ accounts, keyring: 'open', left, canSignIn: true, signIn: null })
      if (url === '/api/keyring/remove' && init?.method === 'POST') {
        asked()
        return removes()
      }
      return new Response('{}', { status: 503 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const shown = async () => {
    const { ServiceAccountsSettings } = await import('./accountsView')
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
  }

  it('is said, with no account left too, tried again only as the button is pressed, and gone once it is removed', async () => {
    let answer: (r: Response) => void = () => {}
    removes = () => new Promise(r => (answer = r))
    await shown()
    await screen.findByText('You signed out of bo@example.net, but the old sign-in is still in your Keychain.')
    expect(asked).not.toHaveBeenCalled()
    const button = screen.getByRole('button', { name: 'Remove old sign-in' })
    button.focus()
    fireEvent.click(button)
    expect((await screen.findByRole('button', { name: 'Removing…' })).getAttribute('aria-disabled')).toBe('true')
    // Kept by the button as it works, and pressed again it does nothing more.
    expect(document.activeElement).toBe(button)
    fireEvent.click(button)
    left = []
    answer(Response.json({ left }))
    const gone = await screen.findByText('The old sign-in was removed from your Keychain.')
    expect(screen.queryByText(/You signed out of/)).toBeNull()
    await waitFor(() => expect(document.activeElement).toBe(gone))
    expect(asked).toHaveBeenCalledTimes(1)
  })

  it('refused again, says so and how to remove it in the system’s own app, and can be tried again', async () => {
    removes = () => Response.json({ left })
    await shown()
    fireEvent.click(await screen.findByRole('button', { name: 'Remove old sign-in' }))
    expect((await screen.findByRole('alert')).textContent).toBe(
      'Mail couldn’t remove it from your Keychain. To remove it yourself, open Keychain Access, search for “Liberation Data Mail”, and delete the one with the account “imap:bo@example.net”.',
    )
    expect((screen.getByRole('button', { name: 'Remove old sign-in' })).getAttribute('aria-disabled')).toBe('false')
  })

  it('isn’t shown with none left, or by a service from before', async () => {
    left = undefined as unknown as string[]
    await shown()
    await screen.findByRole('button', { name: 'Add account…' })
    expect(screen.queryByText(/old sign-in/)).toBeNull()
  })

  describe('is no sign-in: what the page and the app keep of the account stays refused (#814)', () => {
    const id = 'imap:bo@example.net'
    const listed = (state: string) => [{ id, email: 'bo@example.net', name: null, state, provider: 'imap', contacts: null }]
    const signedIn = vi.fn()
    /** Signed out of here, with its sign-in still in the keyring. */
    const signedOutOf = async () => {
      signedIn.mockClear()
      vi.stubGlobal('mailNative', { platform: 'darwin', signedOut: () => {}, signedIn })
      accounts = listed('signed-in')
      const mod = await import('./accounts')
      await mod.refreshAccounts()
      accounts = []
      const out = (async (url: string, init?: RequestInit) => (init?.method === 'DELETE' ? Response.json({ removed: id, revoked: true, left: bo }) : fetch(url))) as unknown as typeof fetch
      await mod.signOut(id, out)
      expect(mod.isSignedOutOf('bo@example.net', id)).toBe(true)
      return mod
    }

    it('as the button is pressed, whether the keyring refuses it or it is removed', async () => {
      const { isSignedOutOf } = await signedOutOf()
      removes = () => Response.json({ left })
      await shown()
      fireEvent.click(await screen.findByRole('button', { name: 'Remove old sign-in' }))
      await screen.findByRole('alert')
      expect(isSignedOutOf('bo@example.net', id)).toBe(true)
      left = []
      fireEvent.click(screen.getByRole('button', { name: 'Remove old sign-in' }))
      await screen.findByText('The old sign-in was removed from your Keychain.')
      expect(isSignedOutOf('bo@example.net', id)).toBe(true)
      expect(isSignedOutOf('bo@example.net')).toBe(true)
      expect(signedIn).not.toHaveBeenCalled()
    })

    it('as the account is listed again, signed out, once it is removed (#839)', async () => {
      const { isSignedOutOf, hasSignIn, knownAccounts } = await signedOutOf()
      removes = () => {
        left = []
        accounts = listed('signed-out')
        return Response.json({ left })
      }
      await shown()
      fireEvent.click(await screen.findByRole('button', { name: 'Remove old sign-in' }))
      await screen.findByRole('button', { name: 'Sign in again…' })
      expect(knownAccounts()!.accounts.map(hasSignIn)).toEqual([false])
      expect(isSignedOutOf('bo@example.net', id)).toBe(true)
      expect(signedIn).not.toHaveBeenCalled()
    })
  })

  it('names each address once, and each system’s own app', async () => {
    const { leftWords, removeLeft, signOut } = await import('./accounts')
    expect(leftWords([bo, 'Liberation Data Mail|bo@example.net', 'Liberation Data Mail|microsoft:cy@example.com'])).toBe(
      'You signed out of bo@example.net and cy@example.com, but the old sign-ins are still in your Keychain.',
    )
    removes = () => Response.json({ left })
    vi.stubGlobal('mailNative', { platform: 'win32' })
    expect(await removeLeft()).toContain(`Credential Manager, choose Windows Credentials, and remove “${bo}”`)
    vi.stubGlobal('mailNative', { platform: 'linux' })
    expect(await removeLeft()).toContain(`delete “${bo}”.`)
    // Signing out leaves saying it to the row: once, where it can be removed.
    const out = (async (url: string, init?: RequestInit) => (init?.method === 'DELETE' ? Response.json({ removed: 'x', revoked: true, left: bo }) : fetch(url))) as unknown as typeof fetch
    expect(await signOut('imap:bo@example.net', out)).toEqual({ error: null, notice: null })
  })
})
