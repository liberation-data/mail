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
  let listed: boolean
  let text: Promise<void> | null
  let held: Promise<void> | null
  let asked: string[]
  let sent: unknown[]
  let pictures: { id: string; name: string }[]
  let looked: Promise<void> | null
  let refused: boolean
  let saved: { attachments: string[]; open: boolean }[]
  // A file of the person's: never attached, or once this settles.
  let upload: Promise<void> | null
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
    listed = true
    text = null
    asked = []
    sent = []
    pictures = []
    looked = null
    refused = false
    saved = []
    upload = null
    vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
    vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
      const url = decodeURIComponent(input)
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
      if (url.startsWith('/api/threads?ids=')) {
        if (away) throw new TypeError('network')
        await held
        return Response.json({ me: ADA, mine: [ADA], threads: url.endsWith(THREAD) ? [thread()] : [], next: null })
      }
      if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: listed && url.includes('place=inbox') ? [thread()] : [], next: null, total: 1, totals: {} })
      if (url.endsWith('/bodies')) await text
      if (url.startsWith('/api/outgoing?name=')) {
        if (!upload) return new Promise<Response>(() => {})
        await upload
        return Response.json({ id: OUT.replace(/.$/, '9'), name: 'plan.pdf', type: 'application/pdf', size: 1, kind: 'pdf' })
      }
      if (url.endsWith('/bodies')) return Response.json({ messages: [{ id: `${THREAD}:m`, text: 'Here it is.', html: null, fetched: true, ...(pictures.length ? { pictures: pictures.map(p => ({ ...p, mimeType: 'image/png', size: 4000, inline: true, local: true, thumb: false, kind: 'photo' })) } : {}) }] })
      if (url.startsWith('/api/outgoing/limit')) return Response.json({ bytes: 25 * 1024 * 1024, file: 1 })
      if (url === '/api/outgoing?attachment=att:1') return Response.json({ id: OUT, name: 'lease.pdf', type: 'application/pdf', size: 2048, kind: 'pdf' })
      if (url.startsWith('/api/outgoing?ids=')) {
        await looked
        return Response.json({ files: url.slice('/api/outgoing?ids='.length).split(',').map(id => ({ id, name: pictures[0]!.name, type: 'image/png', size: 4000, kind: 'photo' })), missing: [] })
      }
      if (refused && url.startsWith('/api/outgoing?attachment=')) return Response.json({ error: 'Not just now.' }, { status: 502 })
      if (url.startsWith('/api/outgoing?attachment=pic:')) return Response.json({ id: OUT.replace(/.$/, url.slice(-1)), name: pictures.find(p => url.endsWith(p.id))!.name, type: 'image/png', size: 4000, kind: 'photo' })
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
  const forward = async (then: (app: typeof import('./app')) => void | Promise<void> = () => {}, route = `forward:${THREAD}`) => {
    vi.resetModules()
    const { loadFromService } = await import('./source')
    const app = await import('./app')
    const { outbox } = await import('./outbox')
    render(<StrictMode><app.App /></StrictMode>)
    await act(async () => void (await loadFromService()))
    await then(app)
    act(() => {
      const id = app.desk.openInstance('compose', { route })
      app.desk.setRoute(id, route)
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

  it('a draft closed before they were known, of a message not among the first listed: they are found as it opens again', async () => {
    listed = false
    known = true
    const { form } = await forward(async () => {
      const { drafts } = await import('./drafts')
      const { forwardRoute } = await import('./compose')
      const route = forwardRoute(`forward:${THREAD}`, { id: `${THREAD}:m` })
      const html = '<p>Begin forwarded message:</p><blockquote><p>Here it is.</p></blockquote>'
      act(() => drafts.add({ id: 'd-old', rev: 1, account: ADA, kind: 'forward', route, threadId: THREAD, inReplyTo: null, to: 'sam@example.org', cc: '', bcc: '', subject: 'Fwd: Lease', html, attachments: ['forwarded:'], sendId: null, open: true, modifiedAt: 1 }))
    }, 'draft:d-old')
    expect(within(form).queryByText(/couldn’t find out/)).toBeNull()
    expect(within(form).getByRole('button', { name: 'Remove lease.pdf' })).toBeTruthy()
  })

  it('Send pressed while the text comes, which then can’t be had: the person is asked at once, though a file is still on its way', async () => {
    let fail = () => {}
    text = new Promise((_, no) => (fail = () => no(new TypeError('network'))))
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: [new File(['x'], 'plan.pdf')] } })
    fireEvent.submit(form)
    fail()
    await settle()
    expect(screen.getByText('Not sent. Mail couldn’t get the text of the message you’re forwarding.')).toBeTruthy()
    // Its answer is taken: it then waits for the file only.
    fireEvent.click(within(form).getByRole('button', { name: 'Send without it' }))
    expect(within(form).getByText('Your message will be sent once its files are attached.')).toBeTruthy()
    expect(outbox.items).toHaveLength(0)
  })

  it('Send pressed while the text comes: the log says what it waits for in Compose, and for how long, as it goes to the Outbox (#664)', async () => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    let come = () => {}
    text = new Promise(r => (come = r))
    known = true
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    expect(outbox.items).toHaveLength(0)
    const { logRef } = await import('./outboxLog')
    const ref = lines[0]?.slice(7, 15) ?? ''
    expect(lines).toEqual([`Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`])
    come()
    await settle()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(logRef(outbox.items[0]!.message.sendId)).toBe(ref)
    expect(lines[1]).toMatch(new RegExp(`^Outbox ${ref}: queued, a forward from (Gmail account 1|the default account) with 1 file \\(2 KB\\), after \\d+ s waiting in Compose; it waits 10 s for Undo$`))
    expect(lines.join('\n')).not.toMatch(/example|Lease|lease/)
  })

  it('Send pressed while the text comes, then a question about it answered Cancel: the log says the wait ended there, and a later Send doesn’t count it (#664)', async () => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    let come = () => {}
    text = new Promise(r => (come = r))
    known = true
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: '' } })
    fireEvent.submit(form)
    const ref = lines[0]?.slice(7, 15) ?? ''
    come()
    await settle()
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(lines[1]).toMatch(new RegExp(`^Outbox ${ref}: Send was called off after \\d+ s waiting in Compose$`))
    fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: 'Papers' } })
    fireEvent.submit(form)
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(lines[2]).toMatch(new RegExp(`^Outbox ${ref}: queued, a forward from .* with 1 file \\(2 KB\\); it waits 10 s for Undo$`))
  })

  it.each([
    ['no one', ''],
    ['not an address', 'sam'],
  ])('Send pressed while the text comes, then To changed to %s: the log says Compose didn’t send it, not that Send was called off (#664)', async (_, to) => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    let come = () => {}
    text = new Promise(r => (come = r))
    known = true
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    const ref = lines[0]?.slice(7, 15) ?? ''
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: to } })
    come()
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(lines.slice(1)).toEqual([expect.stringMatching(new RegExp(`^Outbox ${ref}: not sent, as Compose says after \\d+ s waiting in Compose$`))])
  })

  it('Send pressed while the text comes, then the window closed: the log says nothing went (#664)', async () => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    text = new Promise(() => {})
    known = true
    const { form, app } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    const ref = lines[0]?.slice(7, 15) ?? ''
    act(() => app.desk.close(app.desk.getState().stack.at(-1)!))
    await settle()
    expect(lines).toEqual([`Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`, expect.stringMatching(new RegExp(`^Outbox ${ref}: Compose was closed, nothing sent, after \\d+ s waiting in Compose$`))])
  })

  it('Send pressed while the text comes, then Don’t send yet: the log says Send was called off (#664)', async () => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    text = new Promise(() => {})
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    const ref = lines[0]?.slice(7, 15) ?? ''
    fireEvent.click(within(form).getByRole('button', { name: 'Don’t send yet' }))
    await settle()
    expect(outbox.items).toHaveLength(0)
    expect(lines).toEqual([`Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`, expect.stringMatching(new RegExp(`^Outbox ${ref}: Send was called off after \\d+ s waiting in Compose$`))])
  })

  it('Send pressed while the text comes, which can’t be had, then Send without it while a file comes: the log ends the first wait, and counts the second (#664)', async () => {
    const lines: string[] = []
    vi.stubGlobal('mailNative', { outboxLog: (line: string) => lines.push(line) })
    let fail = () => {}
    text = new Promise((_, no) => (fail = () => no(new TypeError('network'))))
    let arrive = () => {}
    upload = new Promise(r => (arrive = r))
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: [new File(['x'], 'plan.pdf')] } })
    fireEvent.submit(form)
    const ref = lines[0]?.slice(7, 15) ?? ''
    fail()
    await settle()
    fireEvent.click(within(form).getByRole('button', { name: 'Send without it' }))
    arrive()
    await waitFor(() => expect(outbox.items).toHaveLength(1))
    expect(lines).toEqual([
      `Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`,
      expect.stringMatching(new RegExp(`^Outbox ${ref}: not sent: the forwarded text could not be had after \\d+ s waiting in Compose$`)),
      // What it waits for is the known label edge after Send without it: not pinned here.
      expect.stringMatching(new RegExp(`^Outbox ${ref}: Send pressed; it waits in Compose for `)),
      expect.stringMatching(new RegExp(`^Outbox ${ref}: queued, a forward .* after \\d+ s waiting in Compose; it waits 10 s for Undo$`)),
    ])
  })

  it('sent without its text, its draft names the files the message does, so the service takes it for that message and removes it', async () => {
    text = Promise.reject(new TypeError('network'))
    text.catch(() => {})
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.click(within(form).getByRole('button', { name: 'Send without it' }))
    await settle()
    expect(outbox.items[0]!.message).not.toHaveProperty('attachments')
    expect(saved.at(-1)).toMatchObject({ sendId: outbox.items[0]!.message.sendId, attachments: [] })
  })

  it('that draft opened again at start, a file of the person’s on it: its text included, the forwarded files come too', async () => {
    known = true
    const { form } = await forward(async () => {
      const { drafts } = await import('./drafts')
      const { forwardRoute, withoutText } = await import('./compose')
      const route = withoutText(forwardRoute(`forward:${THREAD}`, { id: `${THREAD}:m` }))
      act(() => drafts.add({ id: 'd-went', rev: 1, account: ADA, kind: 'forward', route, threadId: THREAD, inReplyTo: null, to: 'sam@example.org', cc: '', bcc: '', subject: 'Fwd: Lease', html: '<p>Hi</p>', attachments: ['0b6a2c1e-1111-4222-8333-444455557777'], sendId: 'send-00000000000000001', open: true, modifiedAt: 1 }))
    }, 'draft:d-went')
    fireEvent.click(within(form).getByRole('button', { name: 'Include it' }))
    await settle()
    expect(within(form).getByRole('button', { name: 'Remove lease.pdf' })).toBeTruthy()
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

  it('says a small picture in the original’s text isn’t included, and attaches it when asked (#149)', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form, outbox } = await forward()
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
    expect(within(form).queryByRole('list', { name: 'Attachments' })).toBeNull()
    fireEvent.click(within(form).getByRole('button', { name: 'Attach it' }))
    await settle()
    expect(within(form).getByRole('button', { name: 'Remove plan.png' })).toBeTruthy()
    expect(within(form).queryByText(/small picture/)).toBeNull()
    expect(form.querySelector('.ProseMirror')!.contains(document.activeElement)).toBe(true)
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    expect(outbox.items[0]!.message.attachments).toEqual([OUT.replace(/.$/, '1')])
  })

  it('several, beside its files: all attached after them; one removed again is said again', async () => {
    known = true
    pictures = [{ id: 'pic:1', name: 'plan.png' }, { id: 'pic:2', name: 'logo.png' }]
    const { form } = await forward()
    expect(within(form).getByText('2 small pictures in the forwarded message’s text aren’t included.')).toBeTruthy()
    fireEvent.click(within(form).getByRole('button', { name: 'Attach them' }))
    await waitFor(() => expect(saved.at(-1)?.attachments).toEqual([OUT, OUT.replace(/.$/, '1'), OUT.replace(/.$/, '2')]))
    fireEvent.click(within(form).getByRole('button', { name: 'Remove logo.png' }))
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
  })

  it('still said after the conversation is read again', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form } = await forward()
    const { refreshThreads } = await import('./source')
    await act(async () => void (await refreshThreads([THREAD])))
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
  })

  it('one named as one of its files is, which is on it, is still said', async () => {
    known = true
    pictures = [{ id: 'pic:1', name: 'lease.pdf' }, { id: 'pic:2', name: 'lease.pdf' }]
    const { form } = await forward()
    expect(within(form).getByText('2 small pictures in the forwarded message’s text aren’t included.')).toBeTruthy()
    fireEvent.click(within(form).getByRole('button', { name: 'Attach them' }))
    await settle()
    expect(within(form).queryByText(/small picture/)).toBeNull()
    fireEvent.click(within(form).getAllByRole('button', { name: 'Remove lease.pdf' })[2]!)
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
  })

  /** A forward kept with [attachments], opened again. */
  const reopened = (attachments: string[], more: object = {}) =>
    forward(async () => {
      const { drafts } = await import('./drafts')
      const { forwardRoute } = await import('./compose')
      const route = forwardRoute(`forward:${THREAD}`, { id: `${THREAD}:m` })
      const html = '<p>Begin forwarded message:</p><blockquote><p>Here it is.</p></blockquote>'
      act(() => drafts.add({ id: 'd-pic', rev: 1, account: ADA, kind: 'forward', route, threadId: THREAD, inReplyTo: null, to: 'sam@example.org', cc: '', bcc: '', subject: 'Fwd: Lease', html, attachments, sendId: null, open: true, modifiedAt: 1, ...more }))
    }, 'draft:d-pic')

  it('a draft opened again with one of two on it says the other isn’t, once its file has been looked for', async () => {
    pictures = [{ id: 'pic:1', name: 'image.png' }, { id: 'pic:2', name: 'image.png' }]
    let answer = () => {}
    looked = new Promise(r => (answer = r))
    const { form } = await reopened([OUT.replace(/.$/, '1')])
    expect(within(form).queryByText(/small picture/)).toBeNull()
    answer()
    await settle()
    expect(within(form).getByRole('button', { name: 'Remove image.png' })).toBeTruthy()
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
  })

  it('attached to a draft kept without the message’s files, those are still said not to be included', async () => {
    known = true
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form } = await reopened([])
    fireEvent.click(within(form).getByRole('button', { name: 'Attach it' }))
    await settle()
    expect(within(form).getByRole('button', { name: 'Remove plan.png' })).toBeTruthy()
    expect(within(form).getByText('The forwarded message’s attachment isn’t included.')).toBeTruthy()
  })

  it('a draft that says only that the original stays in Drafts has no Attach it with it', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form } = await reopened([], { apart: true })
    expect(within(form).getByText(/^Some of this draft can’t be shown/)).toBeTruthy()
    expect(within(form).queryByRole('button', { name: 'Attach it' })).toBeNull()
  })

  it('with as many files as a message can have, Attach it says why it isn’t attached', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form } = await forward()
    fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: Array.from({ length: 100 }, (_, i) => new File(['x'], `${i}.txt`)) } })
    fireEvent.click(within(form).getByRole('button', { name: 'Attach it' }))
    expect(within(form).getByText('A message can have 100 files at most. One wasn’t attached.')).toBeTruthy()
    expect(within(form).getByText('A small picture in the forwarded message’s text isn’t included.')).toBeTruthy()
  })

  it('the message’s own files, with no room left for them once its text is here, are said not to be attached', async () => {
    known = true
    let come = () => {}
    text = new Promise(r => (come = r))
    const { form } = await forward()
    fireEvent.change(form.querySelector('input[type=file]')!, { target: { files: Array.from({ length: 100 }, (_, i) => new File(['x'], `${i}.txt`)) } })
    come()
    await settle()
    expect(within(form).queryByRole('button', { name: /lease\.pdf/ })).toBeNull()
    expect(within(form).getByText('A message can have 100 files at most. One wasn’t attached.')).toBeTruthy()
  })

  it('taken back from the Outbox, one sent without it says so still, and attaches it', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form, outbox } = await forward()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    const { sendId } = outbox.items[0]!.message
    const { reopen } = await import('./outbox')
    act(() => void reopen(sendId))
    await settle()
    const back = document.querySelector<HTMLElement>('form.compose')!
    fireEvent.click(within(back).getByRole('button', { name: 'Attach it' }))
    await settle()
    expect(within(back).getByRole('button', { name: 'Remove plan.png' })).toBeTruthy()
    expect(within(back).queryByText(/small picture/)).toBeNull()
  })

  it('one that can’t be fetched says why, is tried again, and nothing goes without it', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form, outbox } = await forward()
    refused = true
    fireEvent.click(within(form).getByRole('button', { name: 'Attach it' }))
    await settle()
    expect(within(form).queryByText(/small picture/)).toBeNull()
    fireEvent.change(within(form).getByLabelText('To'), { target: { value: 'sam@example.org' } })
    fireEvent.submit(form)
    expect(outbox.items).toHaveLength(0)
    refused = false
    fireEvent.click(within(form).getByRole('button', { name: /Try again/ }))
    await settle()
    fireEvent.submit(form)
    expect(outbox.items[0]!.message.attachments).toEqual([OUT.replace(/.$/, '1')])
  })

  it('a reply says nothing of them', async () => {
    pictures = [{ id: 'pic:1', name: 'plan.png' }]
    const { form } = await forward(undefined, `reply:${THREAD}`)
    expect(within(form).queryByText(/small picture/)).toBeNull()
  })
})
