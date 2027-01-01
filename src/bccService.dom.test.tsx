// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'
import { addressInput, addressValue, replaceAddresses } from './addressTesting'
import { reachesNothingBehind } from './sheetTesting'

/*
 * A draft made elsewhere with Bcc people, on real mail's path, against a made-up service (#254): the sync keeps no Bcc,
 * so Compose reads it from the server as the draft opens, shows it, and sends nothing until it has it.
 */

const ADA = 'ada@example.org'
const THREAD = `gmail:${ADA}:t:9`
const DRAFT = `gmail:${ADA}:m:web`
/** What the service says when the draft's account has to be signed in to again (#364). */
const ENDED = `Gmail no longer accepts Mail's sign-in. Sign in to ${ADA} again in Settings › Accounts.`
/** Its newer version, made on another device, to someone else. */
const LATEST = `gmail:${ADA}:m:web2`

/** A file on it. */
const FILE = `gmail:${ADA}:a:1`

describe('a draft made elsewhere with Bcc, with the service', () => {
  /** What GET …/sent answers (#179): not sent elsewhere, unless a test says otherwise. */
  let sent: { sent: boolean; message?: { id: string; thread: string } | null; status?: number; held?: Promise<void> }
  /** What GET …/opened answers (#347): the draft made elsewhere as it was read, unless a test says otherwise; or a status. */
  let opened: { signIn?: boolean; same?: boolean; changed?: boolean; latest?: { id: string; thread: string } | null; status?: number; held?: Promise<void> }
  /** What GET …/bcc answers: the people, a status, or a wait. */
  let bcc: { signIn?: boolean; people?: { email: string; name: string | null }[]; status?: number; held?: Promise<void> }
  let asked: string[]
  /** The draft's HTML, if it has any. */
  let draftHtml: string | null
  /** The service says it has words that aren't in what it gives (#438). */
  let draftApart: boolean
  /**
   * The drafts the made-up service keeps, as it gives them back: never `server`, as the service doesn't, but `adopt`, the
   * one made elsewhere it is still to adopt (no uploader here: it stays to adopt).
   */
  let kept: Record<string, Record<string, unknown>>
  /** Each draft saved, as the page sent it. */
  let saved: Record<string, unknown>[]
  /** Whether the service's drafts answer 503 (away): reading them, and saves. */
  let draftsDown: boolean
  /** Whether the draft has a file; and what fetching it to send gives: its id, a refusal, or a wait. */
  let withFile: boolean
  /** How many files it has then, and whether its threads can't be asked for once it was read. */
  let files: number
  let downOnceRead: boolean
  let file: { id: string; status?: number; held?: Promise<void> }
  /** The ids of files to send the service has let go of. */
  let letGo: string[]
  const thread = (): ThreadJson => {
    const from = { email: ADA, name: 'Ada' }
    const to = [{ email: 'tess@example.org', name: null }]
    const at = '2026-12-19T08:00:00Z'
    return {
      id: THREAD, subject: 'Plans', mailbox: 'drafts', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: THREAD,
      latest: { id: DRAFT, from, to, at, snippet: 'Hi Tess' },
      messages: [{ id: DRAFT, from, to, cc: [], at, snippet: 'Hi Tess', subject: 'Plans', hasAttachments: withFile, draft: true, ...(withFile ? { attachments: Array.from({ length: files }, (_, i) => ({ id: i ? `${FILE}${i}` : FILE, name: 'plan.pdf', mimeType: 'application/pdf', size: 2048, inline: false, local: false, kind: 'pdf' as const })) } : {}) } as ThreadJson['messages'][number]],
    }
  }
  const newer = (): ThreadJson => {
    const t = thread()
    const to = [{ email: 'kai@example.org', name: null }]
    return { ...t, id: `${THREAD}2`, conversation: `${THREAD}2`, latest: { ...t.latest, id: LATEST, to }, messages: [{ ...t.messages[0]!, id: LATEST, to }] }
  }
  beforeEach(() => {
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    localStorage.clear()
    localStorage.setItem('mail.firstLook', 'seen 2')
    bcc = { people: [{ email: 'boss@example.com', name: 'Boss' }] }
    opened = { same: true, changed: false, latest: null }
    sent = { sent: false, message: null }
    asked = []
    draftHtml = null
    draftApart = false
    kept = {}
    saved = []
    draftsDown = false
    withFile = false
    files = 1
    downOnceRead = false
    file = { id: 'f0000000-0000-4000-8000-000000000001' }
    letGo = []
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (downOnceRead && url.startsWith('/api/threads?ids=') && asked.some(a => a.endsWith('/bodies'))) return Response.json({}, { status: 503 })
      if (url.startsWith('/api/threads?ids=')) return Response.json({ me: ADA, mine: [ADA], threads: [url.includes(`${THREAD}2`) ? newer() : thread()], next: null })
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: url.includes('place=drafts') ? [thread()] : [], next: null, total: 1, totals: {} })
      if (url.endsWith('/bodies')) return Response.json({ messages: [{ id: url.includes(`${THREAD}2`) ? LATEST : DRAFT, text: 'Hi Tess', html: draftHtml, remoteImages: false, fetched: true, ...(draftApart ? { apart: true } : {}) }] })
      if (url === `/api/messages/${DRAFT}/bcc`) {
        await bcc.held
        if (bcc.status) return Response.json(bcc.signIn ? { error: ENDED, signIn: true } : { error: 'no' }, { status: bcc.status })
        return Response.json({ bcc: bcc.people })
      }
      if (url.startsWith('/api/drafts/') && url.endsWith('/sent')) {
        await sent.held
        return Response.json(sent, { status: sent.status ?? 200 })
      }
      if (url.startsWith('/api/drafts/') && url.includes('/opened?')) {
        await opened.held
        return Response.json(opened.signIn ? { error: ENDED, signIn: true } : opened, { status: opened.status ?? 200 })
      }
      const kind = { name: 'plan.pdf', type: 'application/pdf', size: 2048, kind: 'pdf' }
      if (url === `/api/outgoing?attachment=${FILE}`) {
        const { id, status, held } = file
        await held
        return status ? Response.json({ error: 'Gmail didn’t give Mail the file just now.' }, { status }) : Response.json({ id, ...kind })
      }
      if (url.startsWith('/api/outgoing?ids=')) {
        const ids = url.slice(18).split(',')
        return Response.json({ files: ids.filter(id => !letGo.includes(id)).map(id => ({ id, ...kind })), missing: ids.filter(id => letGo.includes(id)) })
      }
      if (draftsDown && url.startsWith('/api/drafts')) return Response.json({}, { status: 503 })
      if (url === '/api/drafts') return Response.json({ drafts: Object.values(kept) })
      if (url.startsWith('/api/drafts/') && init?.method === 'PUT') {
        const d = JSON.parse(String(init.body)) as Record<string, unknown>
        saved.push(d)
        const { server: _, ...rest } = d
        kept[String(d.id)] = { ...rest, bccFrom: d.bccFrom || null, adopt: kept[String(d.id)]?.adopt ?? d.server ?? null, openedFrom: kept[String(d.id)]?.openedFrom ?? d.server ?? d.openedFrom ?? null, apart: kept[String(d.id)]?.openedFrom ? kept[String(d.id)]!.apart : !d.server && Boolean(d.openedFrom), modifiedAt: Date.now() }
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
  const bccField = (form: HTMLElement) => within(form).queryByRole<HTMLInputElement>('combobox', { name: 'Bcc', hidden: true })
  const bccValue = (form: HTMLElement) => {
    const f = bccField(form)
    return f ? addressValue(f) : undefined
  }

  it('reads its Bcc from the server as it opens, shows it, and sends to them', async () => {
    const { form, outbox } = await openDraft()
    expect(asked).toContain(`GET /api/messages/${DRAFT}/bcc`)
    expect(addressValue(addressInput(form(), 'To'))).toBe('tess@example.org')
    expect(bccValue(form())).toBe('boss@example.com')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org', bcc: 'boss@example.com' })
  })

  describe('with a file on it (#157)', () => {
    beforeEach(() => {
      withFile = true
    })
    const type = async (form: HTMLElement, subject: string) => {
      fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: subject } })
      await settle(1300)
    }

    it('opens with it, and Send waits until it has come, then sends it', async () => {
      let come = () => {}
      file.held = new Promise(r => (come = r))
      const { form, outbox } = await openDraft(true)
      expect(form().textContent).toContain('plan.pdf')
      fireEvent.submit(form())
      await settle()
      expect(outbox.items).toHaveLength(0)
      come()
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(outbox.items[0]!.message.attachments).toEqual([file.id])
    })

    it('closed while Send waits for it, left as it opened: said that it wasn’t sent, and nothing is kept', async () => {
      file.held = new Promise(() => {})
      const { form, outbox, close } = await openDraft(true)
      fireEvent.submit(form())
      await settle()
      close()
      expect(await screen.findByText('Not sent. The message is in Drafts.')).toBeTruthy()
      expect(outbox.items).toHaveLength(0)
      expect(saved).toEqual([])
    })

    it('closed, changed, while it is on its way: named by where it is, then by its own id once it has come', async () => {
      let come = () => {}
      file.held = new Promise(r => (come = r))
      const { form, close } = await openDraft(true)
      await type(form(), 'Plans, again')
      close()
      await settle()
      expect(saved.at(-1)).toMatchObject({ open: false, attachments: [`received:${FILE}`] })
      come()
      await waitFor(() => expect(saved.at(-1)).toMatchObject({ subject: 'Plans, again', open: false, attachments: [file.id] }))
    })

    /** Opens it from Drafts, as a person does. */
    const fromDrafts = async () => {
      vi.resetModules()
      const { loadFromService } = await import('./source')
      const app = await import('./app')
      render(<StrictMode><app.App /></StrictMode>)
      await act(async () => void (await loadFromService()))
      fireEvent.click(screen.getAllByText('Drafts')[0]!)
      await settle()
      const row = await waitFor(() => document.querySelector<HTMLElement>(`[id="row-${THREAD}"]`)!)
      fireEvent.doubleClick(row)
      await settle()
    }

    it('with more files than a message can have, isn’t opened, as no draft of it could be kept, and it is said', async () => {
      files = 101
      await fromDrafts()
      expect(await screen.findByText('This draft has more than 100 files, the most Mail can send. Open it in the app it was made in.')).toBeTruthy()
      expect(document.querySelector('form.compose')).toBeNull()
      cleanup()
      files = 100
      await fromDrafts()
      await waitFor(() => expect(document.querySelector('form.compose')).not.toBeNull())
    }, 30_000)

    it('its files not known, isn’t opened as if it had none, and it is said', async () => {
      withFile = false
      downOnceRead = true
      await fromDrafts()
      expect(await screen.findByText('Mail couldn’t find out what files are on this draft. Try again in a moment.')).toBeTruthy()
      expect(document.querySelector('form.compose')).toBeNull()
    })

    it('changed on another device, what files are on it now not known: not sent, and not opened without them', async () => {
      const { form, outbox, app } = await openDraft(true)
      opened = { same: false, changed: true, latest: { id: LATEST, thread: `${THREAD}2` } }
      withFile = false
      const { mergeThreads } = await import('./store')
      const { toThreads } = await import('./source')
      act(() => void mergeThreads(toThreads([{ me: ADA, mine: [ADA], threads: [newer()], next: null } as unknown as Parameters<typeof toThreads>[0][number]]).threads))
      downOnceRead = true
      fireEvent.submit(form())
      expect(await screen.findByText('Not sent. This draft was changed on another device, and Mail couldn’t find out what files are on it now. Try again in a moment.')).toBeTruthy()
      expect(Object.values(app.desk.getState().routes ?? {})).not.toContain(`server-draft:${LATEST}`)
      expect(outbox.items).toHaveLength(0)
    })

    it('changed on another device to have more files than a message can: that one isn’t offered here', async () => {
      const { form, outbox } = await openDraft(true)
      opened = { same: false, changed: true, latest: { id: LATEST, thread: `${THREAD}2` } }
      files = 101
      fireEvent.submit(form())
      const box = await screen.findByRole('dialog', { name: /^This draft was changed/ })
      expect(within(box).queryByRole('button', { name: 'Open latest version' })).toBeNull()
      expect(outbox.items).toHaveLength(0)
    })

    it('left as it opened, saves nothing: kept, it would be taken over, and closed, deleted there', async () => {
      const { close } = await openDraft(true)
      await settle(1300)
      close()
      await settle()
      expect(saved).toEqual([])
      expect(asked.filter(a => a.startsWith('DELETE /api/drafts/'))).toEqual([])
    })

    it('discarded as it opened, saves nothing and asks for nothing to be deleted there: it stays in Drafts', async () => {
      const { form } = await openDraft(true)
      await settle(1300)
      const before = asked.length
      fireEvent.click(within(form()).getByRole('button', { name: 'Discard' }))
      await settle()
      expect(saved).toEqual([])
      // All that is asked to change: forgetting the one it would have been here, which the service never had.
      expect(asked.slice(before).filter(a => !a.startsWith('GET '))).toEqual([expect.stringMatching(/^DELETE \/api\/drafts\/[^/?]+\?rev=0$/)])
    })

    it('sent as it opened, is saved first as the one made elsewhere, so the service takes that over and sends it', async () => {
      const { form, outbox } = await openDraft(true)
      fireEvent.submit(form())
      await settle()
      expect(outbox.items).toHaveLength(1)
      expect(saved.at(-1)).toMatchObject({ id: outbox.items[0]!.message.draft, server: DRAFT })
    })

    it('changed, says to the service that it has its files, and names each', async () => {
      const { form } = await openDraft(true)
      await type(form(), 'Plans, again')
      expect(saved.at(-1)).toMatchObject({ server: DRAFT, serverFiles: true, attachments: [file.id] })
    })

    it('one that can’t be fetched stays on it, named by where it is, and nothing goes without it', async () => {
      file.status = 502
      const { form, outbox } = await openDraft(true)
      await type(form(), 'Plans, again')
      expect(saved.at(-1)).toMatchObject({ server: DRAFT, attachments: [`received:${FILE}`] })
      fireEvent.submit(form())
      await settle()
      expect(outbox.items).toHaveLength(0)
    })

    it('open as it was for more than a day, its file let go of by the service meanwhile: fetched again before it is sent', async () => {
      const { form, outbox } = await openDraft(true)
      await settle()
      letGo = [file.id]
      file = { id: 'f0000000-0000-4000-8000-000000000002' }
      const later = Date.now() + 25 * 3600_000
      const clock = vi.spyOn(Date, 'now').mockImplementation(() => later)
      try {
        fireEvent.submit(form())
        await waitFor(() => expect(outbox.items).toHaveLength(1))
      } finally {
        clock.mockRestore()
      }
      expect(outbox.items[0]!.message.attachments).toEqual([file.id])
    })

    it('first changed after more than a day, its file let go of meanwhile: fetched again, and named as it is then', async () => {
      const { form } = await openDraft(true)
      await settle()
      letGo = [file.id]
      file = { id: 'f0000000-0000-4000-8000-000000000002' }
      const later = Date.now() + 25 * 3600_000
      const clock = vi.spyOn(Date, 'now').mockImplementation(() => later)
      try {
        await type(form(), 'Plans, again')
        await waitFor(() => expect(saved.at(-1)).toMatchObject({ server: DRAFT, serverFiles: true, subject: 'Plans, again', attachments: [file.id] }))
      } finally {
        clock.mockRestore()
      }
    })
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
    await waitFor(() => expect(bccValue(form())).toBe('boss@example.com'))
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
    await waitFor(() => expect(bccValue(form())).toBe('boss@example.com, ana@example.com, kai@example.org'))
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
    await waitFor(() => expect(bccValue(form())).toBe('boss@example.com'))
    expect(asked.filter(a => a.endsWith('/bcc')).length).toBeGreaterThan(before)
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ bcc: 'boss@example.com' })
  })

  const sheet = () => screen.findByRole('dialog', { name: /^This draft was changed/ })
  const press = (box: HTMLElement, name: string) => act(async () => void fireEvent.click(within(box).getByRole('button', { name })))

  it('its Bcc never read and gone from its server: not sent till the person says so, told those people aren’t included (#347)', async () => {
    bcc = { status: 404 }
    opened = { same: false, changed: false, latest: null }
    const { form, outbox } = await openDraft()
    fireEvent.submit(form())
    const box = await sheet()
    expect(within(box).getByText('This draft was changed or deleted on another device')).toBeTruthy()
    expect(within(box).getByText('You can send this version as it is here. Check who it goes to first. Mail couldn’t read who was in Bcc, so they aren’t included.')).toBeTruthy()
    expect(within(box).queryByRole('button', { name: 'Open latest version' })).toBeNull()
    expect(outbox.items).toHaveLength(0)
    await press(box, 'Cancel')
    expect(outbox.items).toHaveLength(0)
    fireEvent.submit(form())
    await press(await sheet(), 'Send this version')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message.to).toBe('tess@example.org')
    expect(outbox.items[0]!.message.bcc).toBeUndefined()
  })

  it('changed on another device since it was read, nothing changed here: the latest version opens in its place, and nothing is sent (#347)', async () => {
    const { form, outbox, app } = await openDraft()
    opened = { same: false, changed: true, latest: { id: LATEST, thread: `${THREAD}2` } }
    fireEvent.submit(form())
    await waitFor(() => expect(Object.values(app.desk.getState().routes ?? {})).toContain(`server-draft:${LATEST}`))
    expect(app.desk.getState().stack.filter(w => w.startsWith('compose'))).toHaveLength(1)
    await waitFor(() => expect(addressValue(addressInput(form(), 'To'))).toBe('kai@example.org'))
    expect(screen.getByText('Not sent. This draft was changed on another device. Check who it goes to, then send.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('changed there, and here too: this window stays with its words, the latest version opens beside it, and this one can be sent (#347)', async () => {
    const { form, outbox, app } = await openDraft()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, ana@example.org')
    opened = { same: false, changed: true, latest: { id: LATEST, thread: `${THREAD}2` } }
    fireEvent.submit(form())
    const box = await sheet()
    expect(within(box).getByText('This draft was changed on another device')).toBeTruthy()
    // Never the default, nor where the focus starts: Return doesn't send it.
    expect(within(box).getByRole('button', { name: 'Send this version' }).dataset.intent).toBe('normal')
    expect(within(box).getByRole('button', { name: 'Open latest version' }).dataset.intent).toBe('default')
    expect(document.activeElement).not.toBe(within(box).getByRole('button', { name: 'Send this version' }))
    await reachesNothingBehind(box, () => [outbox.items.length, form().textContent, app.desk.getState().stack])
    await press(box, 'Open latest version')
    await waitFor(() => expect(app.desk.getState().stack.filter(w => w.startsWith('compose'))).toHaveLength(2))
    expect(outbox.items).toHaveLength(0)
    const mine = [...document.querySelectorAll<HTMLElement>('form.compose')].find(f => addressValue(addressInput(f, 'To')).includes('ana@'))!
    fireEvent.submit(mine)
    await press(await sheet(), 'Send this version')
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(outbox.items[0]!.message).toMatchObject({ to: 'tess@example.org, ana@example.org', bcc: 'boss@example.com' })
  })

  it('closed while its server is asked, nothing changed in it: nothing is sent, and it is said (#347)', async () => {
    const { form, outbox, close } = await openDraft()
    opened = { same: true, held: new Promise(() => {}) }
    fireEvent.submit(form())
    await settle()
    close()
    expect(await screen.findByText('Not sent. The message is in Drafts.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('changed here while its server is asked: what the window shows then is sent, once (#347)', async () => {
    const { form, outbox } = await openDraft()
    let answer = () => {}
    opened = { same: true, held: new Promise(r => (answer = r)) }
    fireEvent.submit(form())
    fireEvent.submit(form())
    replaceAddresses(addressInput(form(), 'To'), 'ana@example.org')
    await settle()
    expect(outbox.items).toHaveLength(0)
    answer()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    await settle()
    expect(outbox.items).toHaveLength(1)
    expect(outbox.items[0]!.message).toMatchObject({ to: 'ana@example.org', bcc: 'boss@example.com' })
    expect(asked.filter(a => a.includes('/opened?'))).toHaveLength(1)
  })

  it('opened again, or taken back from the Outbox, before the service has answered for it: asked about still (#347)', async () => {
    const { form, outbox, open, close, app } = await openDraft()
    draftsDown = true
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, ana@example.org')
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const { reopen } = await import('./outbox')
    act(() => reopen(outbox.items[0]!.message.sendId))
    await waitFor(() => expect(form()).not.toBeNull())
    opened = { same: false, changed: false, latest: null }
    fireEvent.submit(form())
    await press(await sheet(), 'Cancel')
    const { drafts } = await import('./drafts')
    close()
    await settle()
    expect(app.desk.getState().stack.filter(w => w.startsWith('compose'))).toHaveLength(0)
    open(`draft:${drafts.items[0]!.id}`)
    await settle()
    fireEvent.submit(form())
    await sheet()
    expect(outbox.items).toHaveLength(0)
  })

  it('one Compose can’t hold all of (a table), so kept as a second draft: opened again, it is asked about still (#347)', async () => {
    draftHtml = '<table><tbody><tr><td>Hi Tess</td></tr></tbody></table>'
    const { form, outbox, open, close } = await openDraft(true)
    // Said, so nothing goes missing unseen (#67): as it opens, and as the draft here opens again.
    const said = () => within(form()).queryByText(/^Some of this draft can’t be shown here/)
    expect(said()).not.toBeNull()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, ana@example.org')
    close()
    await settle()
    expect(saved.at(-1)).toMatchObject({ server: null, openedFrom: DRAFT, open: false })
    opened = { same: false, changed: false, latest: null }
    open(`draft:${String(saved.at(-1)!.id)}`)
    await settle()
    expect(said()).not.toBeNull()
    fireEvent.submit(form())
    await sheet()
    expect(outbox.items).toHaveLength(0)
  })

  it('one with words the service can’t give (plain text apart from its HTML, or cut short): a second draft, and said (#438)', async () => {
    draftHtml = '<p>Hi Tess</p>'
    draftApart = true
    const { form, open, close } = await openDraft(true)
    const said = () => within(form()).queryByText('Some of this draft can’t be shown here and won’t be sent. Mail leaves the original in Drafts.')
    expect(said()).not.toBeNull()
    replaceAddresses(addressInput(form(), 'To'), 'ana@example.org')
    close()
    await settle()
    expect(saved.at(-1)).toMatchObject({ server: null, openedFrom: DRAFT, to: 'ana@example.org' })
    open(`draft:${String(saved.at(-1)!.id)}`)
    await settle()
    expect(said()).not.toBeNull()
  })

  it.each([['a table', true], ['words alone', false]])('taken back from the Outbox before the service has kept it, one with %s: said to lack some of it only if it does, then and opened again (#67)', async (_, lacks) => {
    draftHtml = lacks ? '<table><tbody><tr><td>Hi Tess</td></tr></tbody></table>' : '<p>Hi Tess</p>'
    withFile = !lacks
    const { form, outbox, open, close } = await openDraft(true)
    const said = () => within(form()).queryByText(/can’t be shown here/) !== null
    draftsDown = true
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    const { reopen } = await import('./outbox')
    act(() => reopen(outbox.items[0]!.message.sendId))
    await waitFor(() => expect(form()).not.toBeNull())
    expect(said()).toBe(lacks)
    replaceAddresses(addressInput(form(), 'To'), 'ana@example.org')
    draftsDown = false
    close()
    await settle()
    expect(saved.at(-1)).toMatchObject({ server: lacks ? null : DRAFT, openedFrom: DRAFT, to: 'ana@example.org', open: false })
    // Its file, on this one as it was opened, still said to be: else that one isn't taken over (#157).
    expect([saved.at(-1)!.serverFiles, saved.at(-1)!.attachments]).toEqual(lacks ? [undefined, []] : [true, [file.id]])
    open(`draft:${String(saved.at(-1)!.id)}`)
    await settle()
    expect(said()).toBe(lacks)
  })

  it('its server not reached as it is sent: not sent, and said; sent once it answers (#347)', async () => {
    const { form, outbox } = await openDraft()
    opened = { status: 502 }
    fireEvent.submit(form())
    expect(await screen.findByText('Not sent. Mail couldn’t check whether this draft was changed on another device. Try again in a moment.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
    opened = { same: true }
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })

  it('its account to be signed in to again: not sent, and said so, whichever is asked; checked once it is (#364)', async () => {
    bcc = { status: 502, signIn: true }
    const { form, outbox } = await openDraft()
    fireEvent.submit(form())
    expect(await screen.findByText(`Not sent. ${ENDED}`)).toBeTruthy()
    // Send can be pressed again, as after each answer below (a submit here goes through a disabled one too).
    const canSend = () => !within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled
    expect(canSend()).toBe(true)
    // Signed in to since: what it says is as it is now, and whom it goes to is seen before it goes.
    bcc = { people: [{ email: 'boss@example.com', name: null }] }
    fireEvent.submit(form())
    expect(await screen.findByText('Not sent yet. Mail has now read who this draft goes to in Bcc. Check them, then send.')).toBeTruthy()
    expect(bccValue(form())).toBe('boss@example.com')
    expect(canSend()).toBe(true)
    expect(outbox.items).toHaveLength(0)
    opened = { status: 502, signIn: true }
    fireEvent.submit(form())
    expect(canSend()).toBe(false)
    await waitFor(() => expect(canSend()).toBe(true))
    expect(screen.getAllByText(`Not sent. ${ENDED}`).length).toBeGreaterThan(0)
    expect(outbox.items).toHaveLength(0)
    opened = { same: true }
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })

  it('signed in to again but its server not reached then: said as that, not to sign in (#364)', async () => {
    bcc = { status: 502, signIn: true }
    const { form, outbox } = await openDraft()
    bcc = { status: 502 }
    fireEvent.submit(form())
    expect(await screen.findByText('Not sent. Mail couldn’t read who this draft goes to in Bcc just now. Try again in a moment.')).toBeTruthy()
    expect(screen.queryByText(`Not sent. ${ENDED}`)).toBeNull()
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(false)
    expect(outbox.items).toHaveLength(0)
  })

  it('Send pressed again while its server is asked once more: asked once, nothing sent, and with no one in Bcc none are said to be there (#364)', async () => {
    bcc = { status: 502, signIn: true }
    const { form, outbox } = await openDraft()
    let answer = () => {}
    bcc = { people: [], held: new Promise(r => (answer = r)) }
    const before = asked.filter(a => a.endsWith('/bcc')).length
    fireEvent.submit(form())
    expect(within(form()).getByRole<HTMLButtonElement>('button', { name: 'Send' }).disabled).toBe(true)
    fireEvent.submit(form())
    await settle()
    answer()
    expect(await screen.findByText('Not sent yet. Mail has now checked this draft’s Bcc. You can send it now.')).toBeTruthy()
    expect(asked.filter(a => a.endsWith('/bcc'))).toHaveLength(before + 1)
    expect(outbox.items).toHaveLength(0)
    fireEvent.submit(form())
    await waitFor(() => expect(outbox.items).toHaveLength(1))
  })

  it('closed while its server is asked once more: nothing is sent, and it is said (#364)', async () => {
    bcc = { status: 502, signIn: true }
    const { form, outbox, close } = await openDraft()
    bcc = { people: [], held: new Promise(() => {}) }
    fireEvent.submit(form())
    await settle()
    close()
    expect(await screen.findByText('Not sent. The message is in Drafts.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('a 502 that isn’t the service’s own (no JSON) is its server not answering, not a sign-in (#364)', async () => {
    const { draftAsOpened, draftBcc } = await import('./source')
    const page = async () => new Response('<h1>Bad gateway</h1>', { status: 502 })
    expect(await draftBcc(DRAFT, page)).toBeNull()
    expect(await draftAsOpened('d-1', DRAFT, undefined, page)).toBeNull()
  })

  it('a kept draft opened from one is asked about too, as the service names it; one begun here isn’t (#347)', async () => {
    const { form, outbox } = await openKept({ ...keptDraft(''), openedFrom: DRAFT })
    // All of that one is in it: nothing to say (#67).
    expect(within(form()).queryByText(/can’t be shown here/)).toBeNull()
    opened = { same: false, changed: false, latest: null }
    fireEvent.submit(form())
    await sheet()
    expect(asked).toContain(`GET /api/drafts/d-0000000000000001/opened?from=${DRAFT}`)
    expect(outbox.items).toHaveLength(0)
    cleanup()
    // That window's last save, as it closes, first: it isn't this next one's.
    await settle()
    asked = []
    const own = await openKept(keptDraft(''))
    fireEvent.submit(own.form())
    await waitFor(() => expect(own.outbox.items).toHaveLength(1))
    expect(asked.filter(a => a.includes('/opened'))).toEqual([])
  })

  describe('sent from another device already, for all Mail knows (#179)', () => {
    const asks = () => screen.findByRole('dialog', { name: 'This may have been sent already' })
    const looks = () => asked.filter(a => a.endsWith('/sent'))

    it('asks before it sends: Cancel, where the keyboard starts, keeps it; Send anyway, never the default, sends it', async () => {
      sent = { sent: true, message: { id: LATEST, thread: `${THREAD}2` } }
      const { form, outbox } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      let box = await asks()
      expect(outbox.items).toHaveLength(0)
      expect(within(box).getByText('A message that looks like this draft is in Sent. Sending this one could send it twice.')).toBeTruthy()
      expect(within(box).getByRole('button', { name: 'Send anyway' }).dataset.intent).toBe('normal')
      expect(within(box).getByRole('button', { name: 'Show sent message' }).dataset.intent).toBe('default')
      await waitFor(() => expect(document.activeElement).toBe(within(box).getByRole('button', { name: 'Cancel' })))
      await reachesNothingBehind(box, () => [outbox.items.length, form().textContent])
      await press(box, 'Cancel')
      expect(outbox.items).toHaveLength(0)
      // Asked again at the next press.
      fireEvent.submit(form())
      box = await asks()
      await press(box, 'Send anyway')
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(looks()).toHaveLength(2)
    })

    it('Show sent message shows it in Mail, and the draft’s window stays', async () => {
      sent = { sent: true, message: { id: LATEST, thread: `${THREAD}2` } }
      const { form, outbox, app } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      await press(await asks(), 'Show sent message')
      await waitFor(() => expect(asked.some(a => a.includes(`/api/threads?ids=${THREAD}2`))).toBe(true))
      await waitFor(() => expect(app.desk.getState().stack.at(-1)).toBe('mail'))
      expect(app.desk.getState().stack.some(w => w.startsWith('compose'))).toBe(true)
      expect(outbox.items).toHaveLength(0)
    })

    it('Show sent message, that not to be had: said, and the draft isn’t sent', async () => {
      sent = { sent: true, message: { id: LATEST, thread: `gmail:${ADA}:t:gone` } }
      const { form, outbox } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      await press(await asks(), 'Show sent message')
      expect(await screen.findByText('Mail couldn’t open the sent message. Look for it in Sent.')).toBeTruthy()
      expect(form()).not.toBeNull()
      expect(outbox.items).toHaveLength(0)
    })

    it('its message not here: Cancel is the default, with nothing to show', async () => {
      sent = { sent: true, message: null }
      const { form } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      const box = await asks()
      expect(within(box).queryByRole('button', { name: 'Show sent message' })).toBeNull()
      expect(within(box).getByRole('button', { name: 'Cancel' }).dataset.intent).toBe('default')
    })

    it('nothing says so, or it can’t be asked: it goes, asked once', async () => {
      for (const answer of [{ sent: false }, { sent: false, status: 503 }]) {
        sent = answer
        asked = []
        const { form, outbox } = await openKept(keptDraft(''))
        fireEvent.submit(form())
        await waitFor(() => expect(outbox.items).toHaveLength(1))
        expect(looks()).toHaveLength(1)
        cleanup()
        await settle()
      }
    })

    it('one opened from a draft made elsewhere is asked about both ways, once each', async () => {
      const { form, outbox } = await openKept({ ...keptDraft(''), openedFrom: DRAFT })
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(looks()).toHaveLength(1)
      expect(asked.filter(a => a.includes('/opened?'))).toHaveLength(1)
    })

    it('changed there too, that asked about and left for minutes before Send this version: it goes, that not asked again', async () => {
      opened = { same: false, changed: true, latest: null }
      const { form, outbox } = await openKept({ ...keptDraft(''), openedFrom: DRAFT })
      fireEvent.submit(form())
      const box = await sheet()
      const later = Date.now() + 5 * 60_000
      const clock = vi.spyOn(Date, 'now').mockImplementation(() => later)
      try {
        await press(box, 'Send this version')
        await waitFor(() => expect(outbox.items).toHaveLength(1))
      } finally {
        clock.mockRestore()
      }
      // Whether it was sent is asked again, as minutes have passed.
      expect(looks()).toHaveLength(2)
    })

    it('one taken back from the Outbox is asked about, however lately its window opened', async () => {
      const { form, outbox } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      await settle()
      sent = { sent: true, message: null }
      const { reopen } = await import('./outbox')
      act(() => void expect(reopen(outbox.items[0]!.message.sendId)).toBe(true))
      await waitFor(() => expect(form()).not.toBeNull())
      fireEvent.submit(form())
      await asks()
      expect(outbox.items).toHaveLength(0)
    })

    it('one whose window has been open for a minute is asked about, not kept before', async () => {
      const { form, outbox } = await openDraft()
      const later = Date.now() + 61_000
      const clock = vi.spyOn(Date, 'now').mockImplementation(() => later)
      try {
        fireEvent.submit(form())
        await waitFor(() => expect(outbox.items).toHaveLength(1))
      } finally {
        clock.mockRestore()
      }
      expect(looks()).toHaveLength(1)
    })

    it('one whose window has only just opened, not kept before, isn’t asked about', async () => {
      const { form, outbox } = await openDraft()
      fireEvent.submit(form())
      await waitFor(() => expect(outbox.items).toHaveLength(1))
      expect(looks()).toHaveLength(0)
    })

    it('discarded while it is asked about, it isn’t sent, nor asked about', async () => {
      let answer = () => {}
      sent = { sent: true, message: null, held: new Promise(r => (answer = r)) }
      const { form, outbox } = await openKept(keptDraft(''))
      fireEvent.submit(form())
      await settle()
      await press(form(), 'Discard')
      answer()
      await settle()
      expect(outbox.items).toHaveLength(0)
      expect(screen.queryByRole('dialog', { name: 'This may have been sent already' })).toBeNull()
      expect(screen.queryByText('Not sent. The message is in Drafts.')).toBeNull()
      expect(asked.some(a => a.startsWith('DELETE /api/drafts/'))).toBe(true)
    })

    it('closed while it is asked about, it isn’t sent, and that is said', async () => {
      let answer = () => {}
      sent = { sent: false, held: new Promise(r => (answer = r)) }
      const kept = await openKept(keptDraft(''))
      fireEvent.submit(kept.form())
      await settle()
      act(() => {
        for (const w of [...kept.app.desk.getState().stack]) if (w.startsWith('compose')) kept.app.desk.close(w)
      })
      answer()
      await settle()
      expect(kept.outbox.items).toHaveLength(0)
      expect(screen.getByText('Not sent. The message is in Drafts.')).toBeTruthy()
    })
  })

  it('closed before its Bcc was read: kept naming it, opened again it reads it, holds Send until then, and sends to them', async () => {
    let answer = () => {}
    bcc = { ...bcc, held: new Promise(r => (answer = r)) }
    const { form, outbox, open, close } = await openDraft()
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, kai@example.org')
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
    await waitFor(() => expect(bccValue(form())).toBe('boss@example.com'))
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
    replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, kai@example.org')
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
    await waitFor(() => expect(bccValue(form())).toBe('boss@example.com'))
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
      await waitFor(() => expect(bccValue(form())).toBe('boss@example.com'))
      replaceAddresses(addressInput(form(), 'To'), 'tess@example.org, kai@example.org')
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
