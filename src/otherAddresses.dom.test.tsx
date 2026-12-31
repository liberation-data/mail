// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts: an IMAP account's other addresses, given by the person (#275), against a made-up service. */

describe('an IMAP account’s other addresses', () => {
  let aliases: string[]
  let puts: { url: string; body: unknown }[]
  let refuse: string | null
  let pages: number
  let there: boolean
  let slow: Promise<void> | null
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    aliases = ['shop@example.net']
    puts = []
    refuse = null
    pages = 0
    there = true
    slow = null
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        const body = JSON.parse(init.body as string) as { aliases: string[] }
        puts.push({ url, body })
        await slow
        if (refuse) return Response.json({ error: refuse }, { status: 400 })
        aliases = body.aliases.map(a => a.toLowerCase())
        return Response.json({})
      }
      if (init?.method === 'DELETE' || init?.method === 'POST') {
        // Signed out of, its other addresses go with it.
        there = init.method === 'POST'
        aliases = []
        return Response.json({})
      }
      if (url === '/api/accounts')
        return Response.json({
          accounts: [
            ...(there ? [{ id: 'imap:cy@example.net', email: 'cy@example.net', name: null, state: 'signed-in', provider: 'imap', service: 'other', contacts: null, aliases }] : []),
            { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'gmail', contacts: null, aliases: ['ada.l@example.org'] },
          ],
          canSignIn: true,
          signIn: null,
        })
      if (url.startsWith('/api/threads')) {
        pages++
        return Response.json({ me: 'cy@example.net', mine: ['cy@example.net', ...aliases], threads: [], next: null, total: 0 })
      }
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
    // One field: Gmail says its own.
    return screen.findByLabelText<HTMLInputElement>('Other addresses')
  }

  it('are shown, and saved as the field is left or on Return, only when they changed', async () => {
    const field = await open()
    expect(field.value).toBe('shop@example.net')
    fireEvent.blur(field)
    fireEvent.change(field, { target: { value: 'shop@example.net, ' } })
    fireEvent.blur(field)
    await waitFor(() => expect(field.value).toBe('shop@example.net'))
    // The account's own is no other address.
    fireEvent.change(field, { target: { value: 'shop@example.net, CY@example.net' } })
    fireEvent.blur(field)
    await waitFor(() => expect(field.value).toBe('shop@example.net'))
    expect(puts).toEqual([])
    fireEvent.change(field, { target: { value: 'shop@example.net; Cy.B@example.net' } })
    fireEvent.keyDown(field, { key: 'Enter' })
    await waitFor(() => expect(field.value).toBe('shop@example.net, cy.b@example.net'))
    expect(puts).toHaveLength(1)
    expect(puts[0]!.url).toBe('/api/accounts/imap%3Acy%40example.net')
    fireEvent.change(field, { target: { value: '' } })
    fireEvent.blur(field)
    await waitFor(() => expect(puts.at(-1)!.body).toEqual({ aliases: [] }))
  })

  it('what is typed on after Return, before the service has answered, stays, and is saved in its turn', async () => {
    const field = await open()
    let answer = () => {}
    slow = new Promise<void>(done => (answer = done))
    fireEvent.change(field, { target: { value: 'Cy.B@example.net' } })
    fireEvent.keyDown(field, { key: 'Enter' })
    await waitFor(() => expect(puts).toHaveLength(1))
    fireEvent.change(field, { target: { value: 'Cy.B@example.net, sho' } })
    const { useAccounts } = await import('./accounts')
    const Kept = () => <output>{useAccounts()?.accounts[0]?.aliases?.join()}</output>
    render(<Kept />)
    answer()
    await screen.findByText('cy.b@example.net')
    expect(field.value).toBe('Cy.B@example.net, sho')
    fireEvent.change(field, { target: { value: 'Cy.B@example.net, shop@example.net' } })
    fireEvent.blur(field)
    await waitFor(() => expect(field.value).toBe('cy.b@example.net, shop@example.net'))
  })

  it('one that isn’t an address is said and nothing saved; what the service refuses is said too', async () => {
    const field = await open()
    fireEvent.change(field, { target: { value: 'shop@example.net, cy' } })
    fireEvent.blur(field)
    // Heard as well as seen: the field is left by then, and Desk's error under it is no live region.
    const heard = () => screen.getAllByRole('status').map(s => s.textContent).join('')
    await waitFor(() => expect(heard()).toBe('“cy” isn’t an email address. Type whole addresses, with commas between.'))
    expect(field.getAttribute('aria-invalid')).toBe('true')
    expect(puts).toEqual([])
    expect(field.value).toBe('shop@example.net, cy')
    fireEvent.change(field, { target: { value: 'cy, bo' } })
    fireEvent.keyDown(field, { key: 'Enter' })
    await waitFor(() => expect(heard()).toBe('“cy” and “bo” aren’t email addresses. Type whole addresses, with commas between.'))
    // One with a character for private use, which doesn't show, is said by it (#797).
    fireEvent.change(field, { target: { value: 'cy, b\ue000o@example.net' } })
    fireEvent.keyDown(field, { key: 'Enter' })
    await waitFor(() => expect(heard()).toMatch(/^“cy” isn’t an email address\. Type whole addresses, with commas between\. “b\ue000o@example\.net” has a private-use character \(U\+E000\)/))
    expect(puts).toEqual([])
    // Put back as it was: nothing to save, and nothing wrong.
    fireEvent.change(field, { target: { value: 'shop@example.net' } })
    fireEvent.blur(field)
    await waitFor(() => expect(heard()).toBe(''))
    expect(field.getAttribute('aria-invalid')).toBeNull()
    expect(puts).toEqual([])
    refuse = 'Mail keeps 50 other addresses at most for an account.'
    fireEvent.change(field, { target: { value: 'shop@example.net, cy@example.org' } })
    fireEvent.blur(field)
    await waitFor(() => expect(heard()).toBe(refuse))
    expect(field.value).toBe('shop@example.net, cy@example.org')
  })

  it('saved, the mail held is asked for again once the service tells of it, though Settings knew them first', async () => {
    const field = await open()
    const { connectEvents } = await import('./source')
    const heard: Record<string, (e: unknown) => void> = {}
    const stop = connectEvents(fetch, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (heard[k] = l), close() {} }) as unknown as EventSource)
    fireEvent.change(field, { target: { value: 'shop@example.net, cy.b@example.net' } })
    fireEvent.blur(field)
    await waitFor(() => expect(field.value).toBe('shop@example.net, cy.b@example.net'))
    await waitFor(() => expect(puts).toHaveLength(1))
    const before = pages
    heard.accounts!({ data: '{}' })
    await waitFor(() => expect(pages).toBeGreaterThan(before))
    stop()
  })

  it('given again after signing out and in, the mail held since is asked for again too', async () => {
    await open()
    const { addImapAccount, emptyImapForm, setAliases, signOut } = await import('./accounts')
    const { connectEvents } = await import('./source')
    const heard: Record<string, (e: unknown) => void> = {}
    const stop = connectEvents(fetch, () => ({ addEventListener: (k: string, l: (e: unknown) => void) => (heard[k] = l), close() {} }) as unknown as EventSource)
    await signOut('imap:cy@example.net')
    expect((await addImapAccount({ ...emptyImapForm('icloud'), email: 'cy@example.net', password: 'made-up' })).error).toBeUndefined()
    expect(await setAliases('imap:cy@example.net', ['shop@example.net'])).toBeNull()
    const before = pages
    heard.accounts!({ data: '{}' })
    await waitFor(() => expect(pages).toBeGreaterThan(before))
    stop()
  })
})
