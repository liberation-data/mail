// @vitest-environment happy-dom
import { StrictMode } from 'react'
import { act, cleanup, fireEvent, render, within } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { ThreadJson } from './source'
import { addressInput, addressValue } from './addressTesting'

/*
 * A reply's draft kept before the text it quotes was here (#140), to a message older than the first pages Mail loads,
 * opened after a restart (#368): on real mail's path, against a made-up service whose lists don't hold it.
 */

const ADA = 'ada@example.org'
const THREAD = `gmail:${ADA}:t:9`
const FIRST = `gmail:${ADA}:t:1`
const LEASE = `gmail:${ADA}:m:lease`
const words = 'The whole of it, to the last word.'

let asked: string[]
/** The conversation, as the service gives it by its id; null once it has gone. */
let thread: ThreadJson | null
/** Another thread of the conversation, the reply begun from it: in the Inbox's first page, or only by its id. */
let other: ThreadJson | null
let listed: boolean
/** What each thread asked for by its id waits for, when a test says which comes first. */
let until: Record<string, Promise<void>>
let draft: Record<string, unknown>
/** Each test's draft has an id of its own: the app of the one before saves what it holds as the next starts. */
let n = 0

beforeEach(() => {
  vi.stubEnv('VITE_MAIL_SOURCE', 'service')
  localStorage.clear()
  asked = []
  other = null
  listed = false
  until = {}
  const latest = { id: LEASE, from: { email: 'tess@example.org', name: 'Tess Calder' }, to: [{ email: ADA, name: 'Ada' }], at: '2026-01-19T08:00:00Z', snippet: 'The whole' }
  thread = {
    id: THREAD, subject: 'Lease', mailbox: 'archive', quiet: null, unread: false, flagged: false, hasAttachments: false, messageCount: 1, account: ADA, conversation: THREAD, latest,
    messages: [{ ...latest, cc: [], subject: 'Lease', hasAttachments: false } as ThreadJson['messages'][number]],
  }
  draft = {
    id: `d-000000000000000${++n}`, rev: 2, account: ADA, kind: 'reply', route: `reply=${encodeURIComponent(LEASE)}+:${THREAD}`, threadId: THREAD, inReplyTo: LEASE, to: 'tess@example.org', cc: '', bcc: '',
    subject: 'Re: Lease', html: '<p>Yes, Friday</p>', attachments: [], sendId: null, open: false, modifiedAt: Date.parse('2026-01-19T09:00:00Z'), bccFrom: null,
  }
  vi.stubGlobal('EventSource', class { addEventListener() {} close() {} })
  vi.stubGlobal('fetch', vi.fn(async (input: string, init?: RequestInit) => {
    const url = decodeURIComponent(input)
    asked.push(url)
    if (url === '/api/accounts') return Response.json({ accounts: [{ id: `gmail:${ADA}`, email: ADA, name: null, state: 'signed-in' }], canSignIn: true, signIn: null })
    if (url.startsWith('/api/threads?ids=')) {
      const ids = url.slice('/api/threads?ids='.length).split(',')
      await Promise.all(ids.map(id => until[id]))
      return Response.json({ me: ADA, mine: [ADA], threads: [thread, other].filter(t => t && ids.includes(t.id)), next: null })
    }
    if (url.startsWith('/api/threads?place=inbox') && other && listed) return Response.json({ me: ADA, mine: [ADA], threads: [other], next: null, total: 1, totals: {} })
    if (url.startsWith('/api/threads?')) return Response.json({ me: ADA, mine: [ADA], threads: [], next: null, total: 0, totals: {} })
    const read = [thread, other].find(t => t && url === `/api/threads/${t.id}/bodies`)
    if (read) return Response.json({ messages: read.messages.map(m => ({ id: m.id, text: m.id === LEASE ? words : 'Not this', html: null, remoteImages: false, fetched: true })) })
    if (url === '/api/drafts') return Response.json({ drafts: [draft] })
    if (url === `/api/drafts/${String(draft.id)}` && init?.method === 'PUT') {
      const { server: _, ...given } = JSON.parse(String(init.body)) as Record<string, unknown>
      draft = { ...given, modifiedAt: Date.now() }
      return Response.json(draft)
    }
    return Response.json({}, { status: url.startsWith('/api/drafts') ? 200 : 404 })
  }))
})
afterEach(() => {
  cleanup()
  vi.unstubAllGlobals()
  vi.unstubAllEnvs()
})

const settle = () => act(() => new Promise(r => setTimeout(r, 60)))
/** Mail started with [draft] kept, then it opened from Drafts. */
const start = async () => {
  delete (globalThis as { mailDraftsReopened?: unknown }).mailDraftsReopened
  vi.resetModules()
  const { loadFromService } = await import('./source')
  const app = await import('./app')
  const { drafts } = await import('./drafts')
  render(<StrictMode><app.App /></StrictMode>)
  await act(async () => void (await loadFromService()))
  await act(async () => void (await app.restoreDrafts()))
  act(() => {
    const id = app.desk.openInstance('compose', { route: `draft:${String(draft.id)}` })
    app.desk.setRoute(id, `draft:${String(draft.id)}`)
  })
  await settle()
  await act(() => drafts.flushAll())
  return document.querySelector<HTMLElement>('form.compose')!
}
const body = (form: HTMLElement) => form.querySelector('.ProseMirror')!

it('its conversation is asked for, and quoted below what was written; whom it goes to and what it answers stay', async () => {
  const form = await start()
  expect(body(form).textContent).toMatch(/^Yes, Friday.*Tess Calder wrote:/)
  expect(body(form).textContent).toContain(words)
  expect(body(form).querySelectorAll('blockquote')).toHaveLength(1)
  expect(addressValue(addressInput(form, 'To'))).toBe('tess@example.org')
  expect(draft).toMatchObject({ route: `reply:${THREAD}`, inReplyTo: LEASE, account: ADA })
  expect(draft.html).toContain(words)
})

it('another thread of its conversation here already, the one holding the message it quotes is asked for', async () => {
  const before = { ...thread!.latest, id: `gmail:${ADA}:m:before`, at: '2026-01-18T08:00:00Z' }
  other = { ...thread!, id: FIRST, mailbox: 'inbox', conversation: FIRST, latest: before, messages: [{ ...thread!.messages[0]!, ...before }] }
  listed = true
  thread = { ...thread!, conversation: FIRST }
  draft = { ...draft, threadId: FIRST }
  const form = await start()
  expect(body(form).textContent).toMatch(/^Yes, Friday.*Tess Calder wrote:/)
  expect(body(form).textContent).toContain(words)
  expect(draft).toMatchObject({ route: `reply:${THREAD}`, threadId: FIRST, inReplyTo: LEASE, to: 'tess@example.org' })
})

it('the thread it names gone, the message filed in the one the reply was begun from: that is asked for too', async () => {
  other = { ...thread!, id: FIRST, conversation: FIRST, messages: [{ ...thread!.messages[0]!, messageId: '<lease@example.org>' }] }
  thread = null
  draft = { ...draft, threadId: FIRST, route: `reply=${encodeURIComponent('<lease@example.org>')}+:${THREAD}` }
  const form = await start()
  expect(body(form).textContent).toContain(words)
  expect(body(form).querySelectorAll('blockquote')).toHaveLength(1)
})

it.each([
  ['the one it was begun from first', [FIRST, THREAD], ADA, ''],
  ['the one holding the message first', [THREAD, FIRST], ADA, ''],
  ['begun from another account’s, which comes first', [FIRST, THREAD], 'bea@example.org', ''],
  ['begun in its own account’s mailbox, another account’s first', [FIRST, THREAD], 'bea@example.org', `@${ADA}`],
])('neither thread here, they come one after the other (%s): it quotes the message it was to, and goes as it was to', async (_, order, account, by) => {
  // Newer than the message quoted, and from someone else: neither may be taken for it.
  const after = { ...thread!.latest, id: 'gmail:x:m:after', from: { email: 'sam@example.org', name: 'Sam Reed' }, at: '2026-01-19T08:30:00Z' }
  other = { ...thread!, id: FIRST, account, conversation: FIRST, latest: after, messages: [{ ...thread!.messages[0]!, ...after }] }
  thread = { ...thread!, conversation: FIRST }
  draft = { ...draft, threadId: FIRST, route: `reply=${encodeURIComponent(LEASE)}+${by}:${THREAD}` }
  const come: Record<string, () => void> = {}
  for (const id of order) until[id] = new Promise(r => (come[id] = r))
  const form = await start()
  expect(body(form).textContent).toBe('Yes, Friday')
  for (const id of order) {
    come[id]!()
    await settle()
    expect(body(form).textContent).not.toContain('Not this')
  }
  const { drafts } = await import('./drafts')
  await act(() => drafts.flushAll())
  expect(body(form).textContent).toMatch(/^Yes, Friday.*Tess Calder wrote:/)
  expect(body(form).textContent).toContain(words)
  expect(body(form).querySelectorAll('blockquote')).toHaveLength(1)
  expect(addressValue(addressInput(form, 'To'))).toBe('tess@example.org')
  expect(draft).toMatchObject({ route: `reply${by}:${THREAD}`, threadId: FIRST, inReplyTo: LEASE, account: ADA, to: 'tess@example.org', cc: '', subject: 'Re: Lease' })
  expect(draft.html).toContain(words)
})

it('the thread it names here without the message, filed in the one the reply was begun from, now another conversation: quoted from there', async () => {
  const lease = { ...thread!.messages[0]!, messageId: '<lease@example.org>' }
  const before = { ...thread!.latest, id: `gmail:${ADA}:m:before`, at: '2026-01-18T08:00:00Z' }
  // The one it names is in the first page, and the other comes once asked for.
  other = { ...thread!, mailbox: 'inbox', latest: before, messages: [{ ...thread!.messages[0]!, ...before }] }
  listed = true
  thread = { ...thread!, id: FIRST, conversation: FIRST, messages: [lease] }
  draft = { ...draft, threadId: FIRST, route: `reply=${encodeURIComponent('<lease@example.org>')}+:${THREAD}` }
  const form = await start()
  expect(body(form).textContent).toContain(words)
  expect(body(form).textContent).not.toContain('Not this')
  expect(body(form).querySelectorAll('blockquote')).toHaveLength(1)
  expect(draft).toMatchObject({ route: `reply:${THREAD}`, threadId: FIRST, inReplyTo: LEASE, account: ADA, to: 'tess@example.org' })
})

it('its conversation gone: it opens as it was kept, still to quote it', async () => {
  thread = null
  const form = await start()
  expect(body(form).textContent).toBe('Yes, Friday')
  expect(addressValue(addressInput(form, 'To'))).toBe('tess@example.org')
  expect(draft).toMatchObject({ html: '<p>Yes, Friday</p>', inReplyTo: LEASE })
})

it.each([['with its quote in it', { route: `reply:${THREAD}` }], ['once Send was pressed on it', { sendId: 'id-0000000000000001' }]])('%s, the conversation isn’t asked for', async (_, over) => {
  draft = { ...draft, ...over }
  const form = await start()
  expect(body(form).textContent).toBe('Yes, Friday')
  expect(asked).not.toContain(`/api/threads?ids=${THREAD}`)
})

describe('a forward’s draft kept without its text (#371)', () => {
  /** Its message in [THREAD], older than the first pages; begun from [FIRST], another thread of the conversation. */
  const forwarding = () => {
    const before = { ...thread!.latest, id: `gmail:${ADA}:m:before`, at: '2026-01-18T08:00:00Z' }
    other = { ...thread!, id: FIRST, mailbox: 'inbox', conversation: FIRST, latest: before, messages: [{ ...thread!.messages[0]!, ...before }] }
    thread = { ...thread!, conversation: FIRST }
    draft = { ...draft, kind: 'forward', route: `forward=${encodeURIComponent(LEASE)}+:${THREAD}`, threadId: FIRST, inReplyTo: null, to: 'sam@example.org', subject: 'Fwd: Lease', html: '<p>See below</p>' }
  }
  const include = async (form: HTMLElement) => {
    fireEvent.click(within(form).getByRole('button', { name: 'Include it' }))
    await settle()
    await settle()
  }
  const holdsIt = (form: HTMLElement) => {
    expect(body(form).textContent).toMatch(/^See below.*Begin forwarded message:/)
    expect(body(form).textContent).toContain(words)
    expect(body(form).textContent).not.toContain('Not this')
    expect(body(form).querySelectorAll('blockquote')).toHaveLength(1)
  }

  it('gets it though only the thread it was begun from is here: the one it names is asked for', async () => {
    forwarding()
    listed = true
    const form = await start()
    await include(form)
    holdsIt(form)
    const { drafts } = await import('./drafts')
    await act(() => drafts.flushAll())
    expect(draft).toMatchObject({ route: `forward=${encodeURIComponent(LEASE)}:${THREAD}`, threadId: FIRST, to: 'sam@example.org' })
    expect(draft.html).toContain(words)
    // Opened again, its text is in it: not offered once more.
    cleanup()
    const again = await start()
    holdsIt(again)
    expect(within(again).queryByRole('button', { name: 'Include it' })).toBeNull()
  })

  it('gets it with neither here', async () => {
    forwarding()
    const form = await start()
    await include(form)
    holdsIt(form)
  })

  it('gets it from the one it was begun from, when the one it names has gone', async () => {
    forwarding()
    const id = '<lease@example.org>'
    other = { ...thread!, id: FIRST, conversation: FIRST, messages: [{ ...thread!.messages[0]!, messageId: id }] }
    thread = null
    draft = { ...draft, route: `forward=${encodeURIComponent(id)}+:${THREAD}` }
    const form = await start()
    await include(form)
    holdsIt(form)
  })

  it('gets it, and its file, begun in its own account’s mailbox from another account’s thread, the only one here', async () => {
    forwarding()
    listed = true
    other = { ...other!, account: 'bea@example.org' }
    const file = { id: 'a-1', name: 'lease.pdf', mimeType: 'application/pdf', size: 12, image: false, inline: false, local: false }
    thread = { ...thread!, messages: [{ ...thread!.messages[0]!, hasAttachments: true, attachments: [file] } as ThreadJson['messages'][number]] }
    draft = { ...draft, route: `forward=${encodeURIComponent(LEASE)}+@${ADA}:${THREAD}` }
    const form = await start()
    await include(form)
    holdsIt(form)
    expect(within(form).getAllByRole('button', { name: 'Remove lease.pdf' })).toHaveLength(1)
    const { drafts } = await import('./drafts')
    await act(() => drafts.flushAll())
    expect(draft).toMatchObject({ route: `forward=${encodeURIComponent(LEASE)}@${ADA}:${THREAD}`, account: ADA, threadId: FIRST })
  })

  it('gets it from the one it was begun from, when the one it names is here without it, in a conversation of its own', async () => {
    forwarding()
    const id = '<lease@example.org>'
    const lease = { ...thread!.messages[0]!, messageId: id }
    thread = { ...thread!, conversation: THREAD, latest: other!.latest, messages: other!.messages }
    other = { ...other!, latest: { ...lease }, messages: [lease] }
    draft = { ...draft, route: `forward=${encodeURIComponent(id)}+:${THREAD}` }
    const form = await start()
    await include(form)
    holdsIt(form)
  })

  it.each([['once its text is in', true], ['before it is asked for', false]])('its message filed in the other thread and back while it is open, %s: it holds its text and file once, and is kept as it was', async (_, first) => {
    forwarding()
    listed = true
    const id = '<lease@example.org>'
    const file = { id: 'a-1', name: 'lease.pdf', mimeType: 'application/pdf', size: 12, image: false, inline: false, local: false }
    const lease = { ...thread!.messages[0]!, messageId: id, hasAttachments: true, attachments: [file] } as ThreadJson['messages'][number]
    // Two conversations, each here: the one it names holds it, then the other does.
    const holding = { named: { ...thread!, conversation: THREAD, messages: [lease] }, begunIn: { ...other!, account: 'bea@example.org' } }
    const filed = { named: { ...holding.named, latest: other!.latest, messages: other!.messages }, begunIn: { ...holding.begunIn, latest: lease, messages: [lease] } }
    const now = async (at: { named: ThreadJson; begunIn: ThreadJson }) => {
      thread = at.named
      other = at.begunIn
      const { refreshThreads } = await import('./source')
      await act(() => refreshThreads([THREAD, FIRST]))
      await settle()
    }
    thread = holding.named
    other = holding.begunIn
    draft = { ...draft, route: `forward=${encodeURIComponent(id)}+:${THREAD}` }
    const form = await start()
    if (first) await include(form)
    else await now(holding)
    await now(filed)
    if (!first) await include(form)
    for (const at of [filed, holding]) {
      await now(at)
      holdsIt(form)
      expect(within(form).getAllByRole('button', { name: 'Remove lease.pdf' })).toHaveLength(1)
      fireEvent.change(within(form).getByLabelText('Subject'), { target: { value: at === filed ? 'Fwd: Lease, filed' : 'Fwd: Lease, back' } })
      const { drafts } = await import('./drafts')
      await act(() => drafts.flushAll())
      expect(draft).toMatchObject({ account: ADA, threadId: FIRST, to: 'sam@example.org', route: `forward=${encodeURIComponent(id)}:${THREAD}` })
      expect(draft.html).toContain(words)
    }
  })

  it('says so when neither has it any more', async () => {
    forwarding()
    listed = true
    thread = null
    const form = await start()
    await include(form)
    expect(body(form).textContent).toBe('See below')
    expect(within(form).getByRole('button', { name: 'Send without it' })).toBeTruthy()
  })
})
