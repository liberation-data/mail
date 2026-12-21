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
  /**
   * The drafts the made-up service keeps, as it gives them back: never `server`, as the service doesn't, but `adopt`, the
   * one made elsewhere it is still to adopt (no uploader here: it stays to adopt).
   */
  let kept: Record<string, Record<string, unknown>>
  /** Each draft saved, as the page sent it. */
  let saved: Record<string, unknown>[]
  /** Whether the service's drafts answer 503 (away): reading them, and saves. */
  let draftsDown: boolean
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
    kept = {}
    saved = []
    draftsDown = false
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
      if (draftsDown && url.startsWith('/api/drafts')) return Response.json({}, { status: 503 })
      if (url === '/api/drafts') return Response.json({ drafts: Object.values(kept) })
      if (url.startsWith('/api/drafts/') && init?.method === 'PUT') {
        const d = JSON.parse(String(init.body)) as Record<string, unknown>
        saved.push(d)
        const { server: _, ...rest } = d
        kept[String(d.id)] = { ...rest, bccFrom: d.bccFrom || null, adopt: kept[String(d.id)]?.adopt ?? d.server ?? null, modifiedAt: Date.now() }
        return Response.json(kept[String(d.id)])
      }
      if (url.startsWith('/api/drafts')) return Response.json({})
      return new Response('{}', { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  const settle = (ms = 60) => act(() => new Promise(r => setTimeout(r, ms)))
  /** The app started, then the draft made elsewhere opened; [whole]: its body read first, as the Drafts place does, so it is adopted. */
  const openDraft = async (whole = false) => {
    vi.resetModules()
    const { loadDraft, loadFromService } = await import('./source')
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loadFromService()))
    if (whole) await act(async () => void (await loadDraft(THREAD)))
    act(() => {
      const id = app.desk.openInstance('compose', { route: `server-draft:${DRAFT}` })
      app.desk.setRoute(id, `server-draft:${DRAFT}`)
    })
    await settle()
    const open = (route: string) => {
      let id = ''
      act(() => {
        id = app.desk.openInstance('compose', { route })
        app.desk.setRoute(id, route)
      })
      return id
    }
    const close = () => act(() => {
      for (const w of [...app.desk.getState().stack]) if (w.startsWith('compose')) app.desk.close(w)
    })
    return { form: () => document.querySelector<HTMLElement>('form.compose')!, outbox, open, close, app }
  }
  /** A kept draft, as the service gives it back, opened from a draft made elsewhere that names it in `bccFrom`. */
  const keptDraft = (bccFrom: string | null) => ({
    id: 'd-0000000000000001', rev: 2, account: ADA, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '',
    subject: 'Plans', html: '<p>Hi Tess</p>', attachments: [], sendId: null, open: false, modifiedAt: 1, bccFrom,
  })
  /** The app started with [draft] kept, then it opened from Drafts. */
  const openKept = async (draft: Record<string, unknown>) => {
    kept[String(draft.id)] = draft
    // As at a start: the drafts are read again, not taken as read by an earlier test's app.
    delete (globalThis as { mailDraftsReopened?: unknown }).mailDraftsReopened
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loadFromService()))
    await act(async () => void (await app.restoreDrafts()))
    act(() => {
      const id = app.desk.openInstance('compose', { route: `draft:${String(draft.id)}` })
      app.desk.setRoute(id, `draft:${String(draft.id)}`)
    })
    await settle()
    return { form: () => document.querySelector<HTMLElement>('form.compose')!, outbox, app }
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
  it('closed before its Bcc was read: kept naming it, opened again it reads it, holds Send until then, and sends to them', async () => {
    let answer = () => {}
    bcc = { ...bcc, held: new Promise(r => (answer = r)) }
    const { form, outbox, open, close } = await openDraft()
    fireEvent.change(within(form()).getByLabelText('To'), { target: { value: 'tess@example.org, kai@example.org' } })
    close()
    await settle()
    const last = saved.at(-1)!
    expect(last).toMatchObject({ to: 'tess@example.org, kai@example.org', bcc: '', bccFrom: DRAFT })
    const before = asked.filter(a => a.endsWith('/bcc')).length
    open(`draft:${String(last.id)}`)
    await settle()
    expect(asked.filter(a => a.endsWith('/bcc')).length).toBeGreaterThan(before)
    fireEvent.submit(form())
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent yet. Mail is still reading who this draft goes to in Bcc. Try again in a moment.')).toBeTruthy()
    answer()
    await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com'))
    // Saved with them, read: not read again.
    await waitFor(() => expect(saved.at(-1)).toMatchObject({ bcc: 'boss@example.com', bccFrom: '' }))
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org, kai@example.org', bcc: 'boss@example.com' })
  })

  it('closed before its Bcc was read, the answer coming after: kept closed, still naming it', async () => {
    let answer = () => {}
    bcc = { ...bcc, held: new Promise(r => (answer = r)) }
    const { form, close } = await openDraft()
    fireEvent.change(within(form()).getByLabelText('To'), { target: { value: 'tess@example.org, kai@example.org' } })
    close()
    await settle()
    const closed = saved.length
    answer()
    await settle(1500)
    expect(saved.length).toBe(closed)
    expect(Object.values(kept)).toEqual([expect.objectContaining({ open: false, bccFrom: DRAFT })])
  })

  it('a draft kept before Bcc was read from the server (#257) reads it as it opens, and sends to them', async () => {
    const { form, outbox } = await openKept(keptDraft(DRAFT))
    expect(asked).toContain(`GET /api/messages/${DRAFT}/bcc`)
    await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com'))
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'boss@example.com' })
  })

  it('a kept draft whose Bcc was read isn’t read again: one taken out of Bcc stays out', async () => {
    const { form, outbox } = await openKept(keptDraft(null))
    expect(asked.filter(a => a.endsWith('/bcc'))).toHaveLength(0)
    expect(bccField(form())).toBeNull()
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect('bcc' in outbox.items[0]!.message).toBe(false)
  })

  it('a kept draft whose draft made elsewhere has gone (adopted, so this one is it) isn’t held: it is sent', async () => {
    bcc = { status: 404 }
    const { form, outbox } = await openKept(keptDraft(DRAFT))
    expect(asked).toContain(`GET /api/messages/${DRAFT}/bcc`)
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org' })
  })

  it('a kept draft whose Bcc read fails is held, in words, until it is read', async () => {
    bcc = { status: 502 }
    const { form, outbox } = await openKept(keptDraft(DRAFT))
    fireEvent.submit(form())
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(screen.getByText('Not sent. Mail couldn’t read who this draft goes to in Bcc just now. Try again in a moment.')).toBeTruthy()
  })

  describe('one window for a draft made elsewhere and the kept draft opened from it (#260)', () => {
    type App = typeof import('./app')
    const composeWindows = (app: App) => app.desk.getState().stack.filter(w => w.startsWith('compose'))
    const front = (app: App) => app.desk.getState().stack.at(-1)

    it('the draft made elsewhere in a window: its kept draft, opened, brings that window to the front', async () => {
      const { form, app } = await openDraft(true)
      await waitFor(() => expect(bccField(form())?.value).toBe('boss@example.com'))
      fireEvent.change(within(form()).getByLabelText('To'), { target: { value: 'tess@example.org, kai@example.org' } })
      await settle(1500)
      // Kept, naming the one it adopts, its Bcc read: the service gives back neither `server` nor `bccFrom` now.
      const id = String(saved.findLast(d => d.server === DRAFT)!.id)
      expect(kept[id]!.bccFrom || null).toBeNull()
      expect('server' in kept[id]!).toBe(false)
      const [window] = composeWindows(app)
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`draft:${id}`))
      await settle()
      expect(composeWindows(app)).toEqual([window])
      expect(front(app)).toBe(window)
      expect(document.querySelectorAll('form.compose')).toHaveLength(1)
    })

    it('the kept draft in a window: the draft made elsewhere it was opened from, opened, brings that window to the front', async () => {
      // Its Bcc still being read, as it names the one made elsewhere (`bccFrom`).
      bcc = { ...bcc, held: new Promise(() => {}) }
      const { app } = await openKept(keptDraft(DRAFT))
      const [window] = composeWindows(app)
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toEqual([window])
      expect(front(app)).toBe(window)
      expect(document.querySelectorAll('form.compose')).toHaveLength(1)
      // Closed, its save lands here rather than in the next test's service.
      act(() => app.desk.close(window!))
      await settle()
    })

    it('after a restart, the kept draft in a window, its Bcc read: the draft made elsewhere it adopts, opened, brings that window to the front', async () => {
      // As the service lists it at the start: neither `server` nor `bccFrom`, only the one it is still to adopt.
      const { app } = await openKept({ ...keptDraft(null), adopt: DRAFT })
      const [window] = composeWindows(app)
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toEqual([window])
      expect(front(app)).toBe(window)
    })

    it('the kept draft in a window, the service since refusing to adopt the one made elsewhere: that one, opened, opens in a window of its own (#267)', async () => {
      const { app } = await openKept({ ...keptDraft(null), adopt: DRAFT })
      const [window] = composeWindows(app)
      // The uploader found it couldn't adopt it (a copy of its own now): the service no longer names it. Drafts isn't shown.
      kept['d-0000000000000001'] = { ...kept['d-0000000000000001'], adopt: null }
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toHaveLength(2)
      expect(app.desk.getState().routes?.[front(app)!]).toBe(`server-draft:${DRAFT}`)
      expect(app.desk.getState().routes?.[window!]).toBe('draft:d-0000000000000001')
    })

    it('the kept draft in a window, the service not answering: the draft made elsewhere it adopts, opened, still brings that window to the front (#267)', async () => {
      const { app } = await openKept({ ...keptDraft(null), adopt: DRAFT })
      const [window] = composeWindows(app)
      // Refused since, but not asked: the page's list is the last word.
      kept['d-0000000000000001'] = { ...kept['d-0000000000000001'], adopt: null }
      draftsDown = true
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toEqual([window])
      expect(front(app)).toBe(window)
    })

    it('the kept draft in a window closed while the service is asked, not answering: the draft made elsewhere, opened, still opens (#267)', async () => {
      const { app } = await openKept({ ...keptDraft(null), adopt: DRAFT })
      const [window] = composeWindows(app)
      draftsDown = true
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      act(() => app.desk.close(window!))
      await settle()
      expect(composeWindows(app)).toHaveLength(1)
      expect(app.desk.getState().routes?.[front(app)!]).toBe(`server-draft:${DRAFT}`)
    })

    it('the service since refusing to adopt it: the draft made elsewhere, opened twice quickly, opens one window of its own (#267)', async () => {
      const { app } = await openKept({ ...keptDraft(null), adopt: DRAFT })
      kept['d-0000000000000001'] = { ...kept['d-0000000000000001'], adopt: null }
      act(() => app.desk.focus('mail'))
      act(() => app.compose(`server-draft:${DRAFT}`))
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toHaveLength(2)
    })

    it('a draft made elsewhere no kept draft was opened from opens in a window of its own', async () => {
      const { app } = await openKept(keptDraft(null))
      const [window] = composeWindows(app)
      act(() => app.compose(`server-draft:${DRAFT}`))
      await settle()
      expect(composeWindows(app)).toHaveLength(2)
      expect(front(app)).not.toBe(window)
      expect(app.desk.getState().routes?.[front(app)!]).toBe(`server-draft:${DRAFT}`)
    })
  })
})
