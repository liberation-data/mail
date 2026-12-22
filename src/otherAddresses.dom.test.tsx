// @vitest-environment happy-dom
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* Settings › Accounts: an IMAP account's other addresses, given by the person (#275), against a made-up service. */

describe('an IMAP account’s other addresses', () => {
  let aliases: string[]
  let puts: { url: string; body: unknown }[]
  let refuse: string | null
  let pages: number
  beforeEach(() => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    aliases = ['shop@example.net']
    puts = []
    refuse = null
    pages = 0
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        const body = JSON.parse(init.body as string) as { aliases: string[] }
        puts.push({ url, body })
        if (refuse) return Response.json({ error: refuse }, { status: 400 })
        aliases = body.aliases.map(a => a.toLowerCase())
        return Response.json({})
      }
      if (url === '/api/accounts')
        return Response.json({
          accounts: [
            { id: 'imap:cy@example.net', email: 'cy@example.net', name: null, state: 'signed-in', provider: 'imap', service: 'other', contacts: null, aliases },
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
    render(<ServiceAccountsSettings />)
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

  it('one that isn’t an address is said and nothing saved; what the service refuses is said too', async () => {
    const field = await open()
    fireEvent.change(field, { target: { value: 'shop@example.net, cy' } })
    fireEvent.blur(field)
    await screen.findByText('“cy” isn’t an email address. Type whole addresses, with commas between.')
    expect(puts).toEqual([])
    expect(field.value).toBe('shop@example.net, cy')
    refuse = 'Mail keeps 50 other addresses at most for an account.'
    fireEvent.change(field, { target: { value: 'shop@example.net, cy@example.org' } })
    fireEvent.blur(field)
    await screen.findByText(refuse)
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
})
