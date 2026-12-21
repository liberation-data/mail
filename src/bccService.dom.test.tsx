// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'

/*
 * A draft made elsewhere with Bcc people, on real mail's path, against a made-up service (#254): the sync keeps no Bcc,
 * so Compose reads it from the server as the draft opens, shows it, and sends nothing until it has it.
 */

const ADA = 'ada@example.org'
const THREAD = `gmail:${ADA}:t:9`
const DRAFT = `gmail:${ADA}:m:web`

describe('a draft made elsewhere with Bcc, with the service', () => {
  /** What GET …/bcc answers: the people, a status, or a wait. */
  let bcc: { people?: { email: string; name: string | null }[]; status?: number; held?: Promise<void> }
  let asked: string[]
  const thread = (): ThreadJson => {
    const from = { email: ADA, name: 'Ada' }
    const to = [{ email: 'tess@example.org', name: null }]
    const at = '2026-12-19T08:00:00Z'
    return {
      id: THREAD, subject: 'Plans', mailbox: 'drafts', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: THREAD,
      latest: { id: DRAFT, from, to, at, snippet: 'Hi Tess' },
      messages: [{ id: DRAFT, from, to, cc: [], at, snippet: 'Hi Tess', subject: 'Plans', hasAttachments: false, draft: true } as ThreadJson['messages'][number]],
    }
  }
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    bcc = { people: [{ email: 'boss@example.com', name: 'Boss' }] }
    asked = []
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?ids=')) return Response.json({ me: ADA, mine: [ADA], threads: [thread()], next: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: url.includes('place=drafts') ? [thread()] : [], next: null, total: 1, totals: {} })
      if (url.endsWith('/bodies')) return Response.json({ messages: [{ id: DRAFT, text: 'Hi Tess', html: null, remoteImages: false, fetched: true }] })
      if (url === `/api/messages/${DRAFT}/bcc`) {
        await bcc.held
        if (bcc.status) return Response.json({ error: 'no' }, { status: bcc.status })
        return Response.json({ bcc: bcc.people })
      }
      if (url.startsWith('/api/drafts')) return Response.json({ drafts: [] })
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const settle = (ms = 60) => act(() => new Promise(r => setTimeout(r, ms)))
  const openDraft = async () => {
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loadFromService()))
    act(() => {
      const id = app.desk.openInstance('compose', { route: `server-draft:${DRAFT}` })
      app.desk.setRoute(id, `server-draft:${DRAFT}`)
    })
    await settle()
    return { form: () => document.querySelector<HTMLElement>('form.compose')!, outbox }
  }
  const bccField = (form: HTMLElement) => within(form).queryByLabelText<HTMLInputElement>('Bcc')

  it('reads its Bcc from the server as it opens, shows it, and sends to them', async () => {
    const { form, outbox } = await openDraft()
    expect(asked).toContain(`GET /api/messages/${DRAFT}/bcc`)
    expect(within(form()).getByLabelText<HTMLInputElement>('To').value).toBe('tess@example.org')
    expect(bccField(form())!.value).toBe('boss@example.com')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'boss@example.com' })
  })

  it('with none, opens without the field and sends none', async () => {
    bcc = { people: [] }
    const { form, outbox } = await openDraft()
    expect(bccField(form())).toBeNull()
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect('bcc' in outbox.items[0]!.message).toBe(false)
  })

  it('while it is read, nothing is sent; it comes, and then it goes to them too', async () => {
    let answer = () => {}
    bcc = { ...bcc, held: new Promise(r => (answer = r)) }
    const { form, outbox } = await openDraft()
    fireEvent.submit(form())
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent yet. Mail is still reading who this draft goes to in Bcc. Try again in a moment.')).toBeTruthy()
    answer()
    await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com'))
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ bcc: 'boss@example.com' })
  })

  it('someone typed in Bcc while it is read stays, after them, and one typed already isn’t put in twice', async () => {
    let answer = () => {}
    bcc = { people: [{ email: 'boss@example.com', name: null }, { email: 'kai@example.org', name: null }], held: new Promise(r => (answer = r)) }
    const { form, outbox } = await openDraft()
    fireEvent.click(within(form()).getByRole('button', { name: 'Add Bcc' }))
    fireEvent.change(bccField(form())!, { target: { value: 'ana@example.com, kai@example.org' } })
    answer()
    await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com, ana@example.com, kai@example.org'))
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ bcc: 'boss@example.com, ana@example.com, kai@example.org' })
  })

  it('its server not answering: not sent, in words; Send asks again, and once read it goes', async () => {
    bcc = { status: 502 }
    const { form, outbox } = await openDraft()
    fireEvent.submit(form())
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. Mail couldn’t read who this draft goes to in Bcc just now. Try again in a moment.')).toBeTruthy()
    const before = asked.filter(a => a.endsWith('/bcc')).length
    bcc = { people: [{ email: 'boss@example.com', name: null }] }
    // Pressed again, it asks again, and still sends nothing until the answer has come.
    fireEvent.submit(form())
    expect(outbox.items).toHaveLength(0)
    await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com'))
    expect(asked.filter(a => a.endsWith('/bcc')).length).toBeGreaterThan(before)
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ bcc: 'boss@example.com' })
  })

  it('gone from its server since it opened: not sent, as whom it went to in Bcc can’t be known', async () => {
    bcc = { status: 404 }
    const { form, outbox } = await openDraft()
    fireEvent.submit(form())
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. This draft was changed or deleted elsewhere since it opened, so Mail can’t tell who it goes to in Bcc. Open it again from Drafts.')).toBeTruthy()
    expect(document.querySelector('form.compose')).not.toBeNull()
  })
})
