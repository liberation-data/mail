// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts: suggesting people from an account's own contacts (#163), against a made-up service. */

describe('an account’s contacts', () => {
  let contacts: { on: boolean; problem: string | null }
  let state: string
  let puts: { url: string; body: unknown }[]
  let refuse: boolean
  let computer: { available: boolean; on: boolean; failing: boolean }
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    contacts = { on: true, problem: null }
    state = 'signed-in'
    puts = []
    refuse = false
    computer = { available: false, on: false, failing: false }
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url.endsWith('/drafts') && init?.method === 'POST') return Response.json({ notCopied: 0 })
      if (url.endsWith('/copies')) return Response.json({ notInSent: 0 })
      if (init?.method === 'PUT') {
        puts.push({ url, body: JSON.parse(init.body as string) })
        if (refuse) return Response.json({ error: 'Something went wrong in Mail. Try again in a moment.' }, { status: 500 })
        if (url === '/api/contacts/computer') return Response.json((computer = { ...computer, on: (puts.at(-1)!.body as { on: boolean }).on }))
        contacts = { on: (puts.at(-1)!.body as { contacts: boolean }).contacts, problem: null }
        return Response.json({})
      }
      if (url === '/api/contacts/computer') return Response.json(computer)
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
    const { ToastProvider } = await import('@liberation-data/desk/react')
    render(<ToastProvider><ServiceAccountsSettings /></ToastProvider>)
    return screen.findByRole('switch', { name: /^Suggest people from this account’s contacts/ })
  }

  it('has one switch, on the account that has some, saying what is read and where it stays', async () => {
    const toggle = await open()
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
    expect(document.body.textContent).toContain('Mail reads names, organisations, email addresses and photos from iCloud and keeps them on this computer, for search and sender cards too. It never changes them in iCloud. Turning it off deletes the copy here.')
    fireEvent.click(toggle)
    await waitFor(() => expect(puts).toEqual([{ url: '/api/accounts/imap%3Aada%40example.org', body: { contacts: false } }]))
    await waitFor(() => expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('false'))
  })

  it('says which accounts can be added, and what Mail does with an IMAP one: reading, changes and sending, all here now (#221)', async () => {
    await open()
    expect(document.body.textContent).toContain('Gmail, Zoho Mail, iCloud Mail and other IMAP accounts. Microsoft accounts can’t be added yet.')
    fireEvent.click(screen.getByRole('button', { name: 'Add account…' }))
    fireEvent.click(await screen.findByRole('menuitem', { name: 'iCloud Mail' }))
    await screen.findByText('Mail reads, changes and sends this account’s mail, and reads its contacts to suggest who to write to, find people in search and show your names for them.')
    expect(document.body.textContent).not.toMatch(/next update|for now|come later/)
  })

  it('offers no Microsoft sign-in without Mail’s Microsoft client (#217)', async () => {
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Add account…' }))
    await screen.findByRole('menuitem', { name: 'iCloud Mail' })
    expect(screen.queryByRole('menuitem', { name: /Outlook|Microsoft/ })).toBeNull()
  })

  it('goes back when it couldn’t be changed, and says why', async () => {
    const toggle = await open()
    refuse = true
    fireEvent.click(toggle)
    expect((await screen.findByRole('alert')).textContent).toContain('Try again in a moment.')
    expect(toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)).toBe('true')
  })

  it('turned off again before turning them on was answered, are turned off', async () => {
    contacts.on = false
    const toggle = await open()
    fireEvent.click(toggle)
    fireEvent.click(toggle)
    await waitFor(() => expect(puts.map(p => p.body)).toEqual([{ contacts: true }, { contacts: false }]))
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

  /* This computer's own (#152): one switch, for every account. */
  describe('this computer’s', () => {
    const find = () => screen.findByRole('switch', { name: /^Suggest people from this computer’s contacts/ })
    const checked = (el: HTMLElement) => el.getAttribute('aria-checked') ?? String((el as HTMLInputElement).checked)

    it('has a switch of its own where there are some, and says what is read; none where there are none', async () => {
      await open()
      await waitFor(() => expect(fetch).toHaveBeenCalledWith('/api/contacts/computer'))
      expect(screen.queryByRole('switch', { name: /this computer’s contacts/ })).toBeNull()
      cleanup()
      computer = { available: true, on: true, failing: false }
      await open()
      const toggle = await find()
      expect(checked(toggle)).toBe('true')
      expect(document.body.textContent).toContain('Mail reads names, organisations, email addresses and photos from this computer’s address books')
      expect(document.body.textContent).toContain('They are used in search and on sender cards too. Mail never changes them, and holds them only while it runs. Turning it off forgets them.')
      expect(document.body.textContent).not.toContain('Mail can’t read all of this computer’s contacts')
      fireEvent.click(toggle)
      await waitFor(() => expect(puts).toEqual([{ url: '/api/contacts/computer', body: { on: false } }]))
      expect(checked(toggle)).toBe('false')
    })

    it('goes back when it couldn’t be changed, and says why', async () => {
      computer = { available: true, on: true, failing: false }
      await open()
      refuse = true
      const toggle = await find()
      fireEvent.click(toggle)
      expect((await screen.findByRole('alert')).textContent).toContain('Try again in a moment.')
      expect(checked(toggle)).toBe('true')
    })

    it('says so while some can’t be read, and not once turned off', async () => {
      computer = { available: true, on: true, failing: true }
      await open()
      const toggle = await find()
      expect(document.body.textContent).toContain('Mail can’t read all of this computer’s contacts at the moment and will try again later.')
      fireEvent.click(toggle)
      await waitFor(() => expect(document.body.textContent).not.toContain('Mail can’t read all of this computer’s contacts'))
    })
  })

  /* Google's (#178): off until asked for, and asked for in the browser. */
  describe('a Google account’s', () => {
    let signIn: { state: string; contacts?: string | null; error?: string } | null
    let google: { on: boolean; problem: string | null; ask: boolean }
    let deletes: string[]
    let hold: Promise<void> | null
    const startSignIn = vi.fn(async () => {
      signIn = { state: 'waiting', contacts: 'gmail:ada@example.org' }
      return { ok: true }
    })
    beforeEach(() => {
      signIn = null
      google = { on: false, problem: null, ask: true }
      deletes = []
      hold = null
      startSignIn.mockClear()
      vi.stubGlobal('mailNative', { startSignIn, accountsChanged() {} })
      vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
        if (url.endsWith('/drafts')) return Response.json({ notCopied: 0 })
        if (url.endsWith('/copies')) return Response.json({ notInSent: 0 })
        if (init?.method === 'DELETE') {
          deletes.push(url)
          await hold
          signIn = { state: 'cancelled', contacts: 'gmail:ada@example.org' }
          return Response.json({})
        }
        if (init?.method === 'PUT') {
          puts.push({ url, body: JSON.parse(init.body as string) })
          google = { ...google, on: (puts.at(-1)!.body as { contacts: boolean }).contacts }
          return Response.json({})
        }
        if (url === '/api/accounts')
          return Response.json({ accounts: [{ id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'gmail', contacts: google }], canSignIn: true, signIn })
        return Response.json({ ownRepliesRead: true, name: null })
      }))
    })
    const on = (toggle: HTMLElement) => toggle.getAttribute('aria-checked') ?? String((toggle as HTMLInputElement).checked)

    it('are off, and turning them on asks Google in the browser, and says when it did', async () => {
      const toggle = await open()
      expect(on(toggle)).toBe('false')
      expect(document.body.textContent).toContain('It never changes them in Google Contacts. Turning it on asks for Google’s permission in your browser.')
      fireEvent.click(toggle)
      await screen.findByText('Allow it in your browser, and tick both boxes there: its mail and its contacts. Mail is waiting for Google.')
      expect(startSignIn).toHaveBeenCalledWith('gmail:ada@example.org')
      // Asked for isn't on.
      expect(on(toggle)).toBe('false')
      expect(puts).toEqual([])
      google = { on: true, problem: null, ask: false }
      signIn = { state: 'signed-in', contacts: 'gmail:ada@example.org' }
      await screen.findByText('Google gave its permission. Mail is reading these contacts now.')
      expect(on(toggle)).toBe('true')
      expect(document.body.textContent).toContain('Google’s permission lasts until you sign out.')
      fireEvent.click(toggle)
      await waitFor(() => expect(puts).toEqual([{ url: '/api/accounts/gmail%3Aada%40example.org', body: { contacts: false } }]))
      await waitFor(() => expect(on(toggle)).toBe('false'))
      expect(deletes).toEqual([])
      expect(document.body.textContent).not.toContain('Google gave its permission')
    })

    it('refused there, go back off and say why', async () => {
      const toggle = await open()
      fireEvent.click(toggle)
      await screen.findByText(/^Allow it in your browser/)
      signIn = { state: 'failed', contacts: 'gmail:ada@example.org', error: 'Google wasn’t given permission, so this account’s contacts stay off. Its mail works as before.' }
      expect((await screen.findByRole('alert')).textContent).toContain('contacts stay off')
      expect(on(toggle)).toBe('false')
      expect(puts).toEqual([])
    })

    it('given up with Cancel, end it in the service too, before they are asked for again', async () => {
      const toggle = await open()
      fireEvent.click(toggle)
      await screen.findByText(/^Allow it in your browser/)
      let ended = () => {}
      hold = new Promise<void>(r => (ended = r))
      fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
      await waitFor(() => expect(deletes).toEqual(['/api/accounts/sign-in?contacts=gmail%3Aada%40example.org']))
      expect(screen.queryByText(/^Allow it in your browser/)).toBeNull()
      expect(on(toggle)).toBe('false')
      // The service still at it (signing out of another account, say): its end must not be the new asking's.
      fireEvent.click(toggle)
      await screen.findByText(/^Allow it in your browser/)
      await new Promise(r => setTimeout(r, 20))
      expect(startSignIn).toHaveBeenCalledTimes(1)
      ended()
      await waitFor(() => expect(startSignIn).toHaveBeenCalledTimes(2))
      expect(puts).toEqual([])
    })

    it('given up with Cancel, give the keyboard back to the switch, as Google’s sign-in does to its button', async () => {
      const toggle = await open()
      toggle.focus()
      fireEvent.click(toggle)
      const cancel = await screen.findByRole('button', { name: 'Cancel' })
      cancel.focus()
      fireEvent.click(cancel)
      expect(document.activeElement).toBe(toggle)

      const add = screen.getByRole('button', { name: 'Add account…' })
      add.focus()
      fireEvent.click(add)
      fireEvent.click(await screen.findByRole('menuitem', { name: 'Google' }))
      const cancelAdd = await screen.findByRole('button', { name: 'Cancel' })
      cancelAdd.focus()
      fireEvent.click(cancelAdd)
      expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Add account…' }))
    })

    it('given up elsewhere, aren’t waited for', async () => {
      const toggle = await open()
      fireEvent.click(toggle)
      await screen.findByText(/^Allow it in your browser/)
      signIn = { state: 'cancelled', contacts: 'gmail:ada@example.org' }
      await waitFor(() => expect(screen.queryByText(/^Allow it in your browser/)).toBeNull())
      expect(document.body.textContent).not.toContain('Google gave its permission')
    })

    it('allowed, but not to be read, don’t say that they are being read', async () => {
      const toggle = await open()
      fireEvent.click(toggle)
      await screen.findByText(/^Allow it in your browser/)
      google = { on: true, problem: 'unavailable', ask: false }
      signIn = { state: 'signed-in', contacts: 'gmail:ada@example.org' }
      await screen.findByText(/^Google Contacts isn’t set up for this copy of Mail yet/)
      expect(document.body.textContent).not.toContain('Mail is reading these contacts now')
      // People read before the API went off are kept.
      expect(document.body.textContent).not.toContain('no one from there is suggested')
    })

    it('with the permission given already, are just turned on', async () => {
      google.ask = false
      const toggle = await open()
      fireEvent.click(toggle)
      await waitFor(() => expect(puts).toHaveLength(1))
      expect(startSignIn).not.toHaveBeenCalled()
    })

    it('say when the permission was taken back, and when this copy of Mail can’t read them', async () => {
      google.problem = 'refused'
      const toggle = await open()
      expect(on(toggle)).toBe('false')
      expect(document.body.textContent).toContain('Mail no longer has Google’s permission to read this account’s contacts, so this was turned off. Turn it on to ask again. Its mail still works.')
      // The mail's sign-in is fine: there is nothing to sign in to again.
      expect(screen.queryByRole('button', { name: 'Sign in again…' })).toBeNull()
      google = { on: true, problem: 'unavailable', ask: false }
      const { refreshAccounts } = await import('./accounts')
      await refreshAccounts()
      await screen.findByText(/^Google Contacts isn’t set up for this copy of Mail yet/)
    })

    it('are told of when signing out, while they are on', async () => {
      google = { on: true, problem: null, ask: false }
      await open()
      fireEvent.click(screen.getByRole('button', { name: 'Sign out…' }))
      await screen.findByText(/^The account’s mail and contacts on this computer are removed/)
    })

    it('a sign-in waiting isn’t told another’s end', async () => {
      const { signIn: start } = await import('./accounts')
      const waiting = start(fetch, async () => {})
      signIn = { state: 'signed-in', contacts: 'gmail:ada@example.org' }
      startSignIn.mockClear()
      expect(await waiting).toEqual({ cancelled: true })
    })
  })

  it('a sign-out that fails after its row has gone says so on the page, by the account’s address (#252)', async () => {
    await open()
    let fail!: () => void
    const failing = new Promise<Response>(resolve => (fail = () => resolve(Response.json({ error: 'IMAP said NO [UNAVAILABLE]' }, { status: 500 }))))
    const answer = vi.mocked(globalThis.fetch).getMockImplementation()!
    let gone = false
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'DELETE') return failing
      // Left out while on its way out; back, signed out, once that failed.
      if (url === '/api/accounts' && gone) return Response.json({ accounts: [{ id: 'imap:bo@example.net', email: 'bo@example.net', name: null, state: 'signed-in', provider: 'imap', service: 'other', contacts: null }], canSignIn: true, signIn: null })
      return answer(url, init)
    }))
    fireEvent.click(screen.getAllByRole('button', { name: 'Sign out…' })[0]!)
    fireEvent.click(await screen.findByRole('button', { name: 'Sign out' }))
    await screen.findByRole('button', { name: 'Signing out…' })
    gone = true
    const { refreshAccounts } = await import('./accounts')
    await refreshAccounts()
    await waitFor(() => expect(screen.queryByText('ada@example.org')).toBeNull())
    gone = false
    state = 'signed-out'
    fail()
    const said = await screen.findByText('Mail couldn’t sign out of ada@example.org. Try again.')
    expect(said.closest('.account')).toBeNull()
    // A refusal, in the page's error style like the rest of its refusals.
    expect(said.getAttribute('role')).toBe('alert')
    expect(said.className).toContain('bad')
    expect(document.body.textContent).not.toContain('UNAVAILABLE')
    // Listed again, signed out, to sign out of again or in to.
    await screen.findByText('ada@example.org')
  })

  it('signing out says its contacts go too', async () => {
    await open()
    fireEvent.click(screen.getAllByRole('button', { name: 'Sign out…' })[0]!)
    await screen.findByText('The account’s mail and contacts on this computer are removed, and Mail forgets its password. They stay in iCloud, and come back if you add the account again.')
  })
})
