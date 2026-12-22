// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* New invitation on real mail's path, against a made-up service: who isn't a guest goes by the From account's aliases (#275). */

const ADA = 'ada@example.org'

describe('New invitation, with the service', () => {
  /** What GET /api/accounts waits for before it answers. */
  let held: Promise<void>
  let answer: () => void
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    held = new Promise<void>(r => (answer = r))
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string) => {
      const url = decodeURIComponent(input)
      if (url === '/api/accounts') {
        await held
        return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in', aliases: ['ada.l@example.net'] }], canSignIn: true, signIn: null })
      }
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA, 'ada.l@example.net'], threads: [], next: null, total: 0, totals: {} })
      if (url === '/api/drafts') return Response.json({ drafts: [] })
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })

  it('waits for the accounts, then a guest that is only the account’s alias is no one to invite', async () => {
    vi.resetModules()
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<app.App />)
    act(() => {
      const id = app.desk.openInstance('invite', { route: 'invite' })
      app.desk.setRoute(id, 'invite')
    })
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeTruthy())
    const form = () => document.querySelector<HTMLElement>('form.new-invite')!
    const type = (label: string, value: string) => fireEvent.change(within(form()).getByLabelText(label), { target: { value } })
    const send = () => within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' })
    type('What', 'Planning')
    type('Guests', 'Ada <Ada.L@example.net>')
    expect(send().disabled).toBe(true)
    expect(within(form()).getByText('Getting your accounts…')).toBeTruthy()
    // Its key neither.
    fireEvent.keyDown(within(form()).getByLabelText('What'), { key: 'D', code: 'KeyD', ctrlKey: true, shiftKey: true })
    expect(outbox.items).toHaveLength(0)

    await act(async () => answer())
    await waitFor(() => expect(send().disabled).toBe(false))
    expect(within(form()).queryByText('Getting your accounts…')).toBeNull()
    fireEvent.click(send())
    expect(await within(form()).findByText('Add someone to invite.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    type('Guests', 'Ada <Ada.L@example.net>, bo@example.net')
    fireEvent.click(send())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })
})
