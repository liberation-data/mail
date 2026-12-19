// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'

/* Forwarding on real mail's path, against a made-up service: what files a message has is known only once it is asked. */

const ADA = 'ada@example.org'
const THREAD = `gmail:${ADA}:t:1`
const OUT = '0b6a2c1e-1111-4222-8333-444455556666'

describe('a forward with the service', () => {
  let known: boolean
  let away: boolean
  let held: Promise<void> | null
  let asked: string[]
  let sent: unknown[]
  let saved: { attachments: string[]; open: boolean }[]
  const thread = (): ThreadJson => {
    const from = { email: 'zoe@example.net', name: 'Zoe' }
    const to = [{ email: ADA, name: null }]
    const at = '2026-12-01T00:00:00Z'
    return {
      id: THREAD, subject: 'Lease', mailbox: 'inbox', quiet: null, unread: false, flagged: false, hasAttachments: true, messageCount: 1, account: ADA, conversation: THREAD,
      latest: { id: `${THREAD}:m`, from, to, at, snippet: 'Hello' },
      messages: [{ id: `${THREAD}:m`, from, to, cc: [], at, snippet: 'Hello', subject: 'Lease', hasAttachments: true, first: true, ...(known ? { attachments: [{ id: 'att:1', name: 'lease.pdf', mimeType: 'application/pdf', size: 2048, inline: false, local: false, kind: 'pdf' }] } : {}) }],
    }
  }
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    known = away = false
    held = null
    asked = []
    sent = []
    saved = []
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?ids=')) {
        if (away) throw new TypeError('network')
        await held
        return Response.json({ me: ADA, mine: [ADA], threads: [thread()], next: null })
      }
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: url.includes('place=inbox') ? [thread()] : [], next: null, total: 1, totals: {} })
      if (url.endsWith('/bodies')) return Response.json({ messages: [{ id: `${THREAD}:m`, text: 'Here it is.', html: null, fetched: true }] })
      if (url.startsWith('/api/outgoing/limit')) return Response.json({ bytes: 25 * 1024 * 1024, file: 1 })
      if (url === '/api/outgoing?attachment=att:1') return Response.json({ id: OUT, name: 'lease.pdf', type: 'application/pdf', size: 2048, kind: 'pdf' })
      if (url.startsWith('/api/drafts/') && init?.method === 'PUT') {
        saved.push(JSON.parse(String(init.body)))
        return Response.json({})
      }
      if (url === '/api/send') {
        sent.push(JSON.parse(String(init!.body)))
        return Response.json({ id: 'x' })
      }
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const settle = (ms = 60) => act(() => new Promise(r => setTimeout(r, ms)))
  const forward = async () => {
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loadFromService()))
    act(() => {
      const id = app.desk.openInstance('compose', { route: `forward:${THREAD}` })
      app.desk.setRoute(id, `forward:${THREAD}`)
    })
    await settle()
    return { form: document.querySelector<HTMLElement>('form.compose')!, outbox, app }
  }

  it('asks for the files a message shows none of yet, and starts with them; the draft names them at once', async () => {
    known = false
    const running = forward()
    known = true
    const { form } = await running
    expect(within(form).getByRole('button', { name: 'Remove lease.pdf' })).toBeTruthy()
    expect(asked.filter(a => a.includes('attachment='))).toEqual(['POST /api/outgoing?attachment=att:1'])
    await waitFor(() => expect(saved.at(-1)?.attachments).toEqual([OUT]))
  })

  it('when they can’t be found out it says so and doesn’t send; tried again they come', async () => {
    away = true
    const { form, outbox } = await forward()
    expect(form.querySelector('.ProseMirror')!.textContent).toContain('Here it is.')
    expect(within(form).getByText('Mail couldn’t find out what files are on the message you’re forwarding.')).toBeTruthy()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText(/^Not sent\. Mail couldn’t find out/)).toBeTruthy()
    away = false
    known = true
    fireEvent.click(within(form).getByRole('button', { name: 'Try again' }))
    await settle()
    expect(within(form).getByRole('button', { name: 'Remove lease.pdf' })).toBeTruthy()
    fireEvent.submit(form)
    expect(outbox.items[0]!.message.attachments).toEqual([OUT])
  })

  it('closed while they are asked for: the late answer doesn’t open its draft again, or fetch anything', async () => {
    let answer = () => {}
    held = new Promise(r => (answer = r))
    const { form, app } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    act(() => app.desk.close(app.desk.getState().stack.at(-1)!))
    await settle()
    expect(saved.at(-1)).toMatchObject({ open: false, attachments: ['forwarded:'] })
    known = true
    answer()
    await settle(1200)
    expect(saved.at(-1)).toMatchObject({ open: false, attachments: ['forwarded:'] })
    expect(asked.some(a => a.includes('attachment='))).toBe(false)
  })

  it('or left out, it goes without', async () => {
    away = true
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    const leave = within(form).getByRole('button', { name: 'Leave them out' })
    leave.focus()
    fireEvent.click(leave)
    // The button goes: the keyboard is in the message, not nowhere.
    expect(form.querySelector('.ProseMirror')!.contains(document.activeElement)).toBe(true)
    fireEvent.submit(form)
    expect(outbox.items[0]!.message).not.toHaveProperty('attachments')
  })

  it('one with no files starts with none, and Send doesn’t wait', async () => {
    const { form, outbox } = await forward()
    expect(within(form).queryByRole('list', { name: 'Attachments' })).toBeNull()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    expect(outbox.items).toHaveLength(1)
  })
})
