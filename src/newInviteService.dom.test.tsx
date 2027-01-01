// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { Invite } from './invites'
import { addressInput, replaceAddresses } from './addressTesting'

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
    const type = (label: string, value: string) => (['To', 'Cc', 'Bcc', 'Guests'].includes(label) ? replaceAddresses(addressInput(form(), label), value) : fireEvent.change(within(form()).getByLabelText(label), { target: { value } }))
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

  it('one date of a repeating one (#567): sent, though its only guest is an alias of the account’s by now', async () => {
    vi.resetModules()
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    const { changeInvite } = await import('./invites')
    render(<app.App />)
    await act(async () => answer())
    const planned = { summary: 'Planning', date: '2099-12-22', start: '08:00', end: '09:00', repeat: { every: 'weekly' } }
    act(() => changeInvite({ organised: 'e1', sequence: 1, cancelled: false, planned, organizer: { email: ADA, name: null }, guestAnswers: [{ email: 'ada.l@example.net', name: null, answer: null }], dates: [] } as unknown as Invite, '2099-12-29'))
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeTruthy())
    const form = () => document.querySelector<HTMLElement>('form.new-invite')!
    fireEvent.change(within(form()).getByLabelText('Start'), { target: { value: '10:00' } })
    await waitFor(() => expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false))
    fireEvent.click(within(form()).getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })

  it('one taken back, written to go from an account signed out of since, asks for another in From, though only one is left (#840)', async () => {
    vi.resetModules()
    const app = await import('./app')
    const { outbox, takenBack } = await import('./outbox')
    const event = { summary: 'Planning', date: '2099-12-22', start: '08:00', end: '09:00' }
    takenBack.set('send-000000000001', { message: { to: 'bo@example.net', subject: 'Planning', text: '', html: '', sendId: 'send-000000000001', account: `${ADA}/imap`, event }, route: 'invite', toShown: 'Bo', tries: 1, state: { k: 'failed', error: 'No.', uncertain: false } })
    render(<app.App />)
    await act(async () => answer())
    act(() => {
      const id = app.desk.openInstance('invite', { route: 'outbox:send-000000000001' })
      app.desk.setRoute(id, 'outbox:send-000000000001')
    })
    await waitFor(() => expect(document.querySelector('form.new-invite')).toBeTruthy())
    const form = within(document.querySelector<HTMLElement>('form.new-invite')!)
    fireEvent.click(await form.findByRole('button', { name: /^From/ }))
    fireEvent.click(document.querySelector('.desk-popup-list [role=option]')!)
    await waitFor(() => expect(form.getByRole('button', { name: /^From/ }).textContent).toContain(ADA))
    fireEvent.click(form.getByRole('button', { name: 'Send' }))
    await waitFor(() => expect(outbox.items.map(q => q.message.account)).toEqual([ADA]))
  })
})
