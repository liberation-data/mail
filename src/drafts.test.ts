import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { answers, closedDrafts, createDrafts, draftIdOf, draftRoute, isBlank, liveDraft, memoryBackend, reopenDrafts, serviceBackend, textOf, triesBefore } from './drafts'
import type { Draft, DraftBackend } from './drafts'
import { createOutbox } from './outbox'
import type { Outgoing, SendResult } from './source'

const draft = (over: Partial<Draft> = {}): Draft => ({
  id: 'd-0000000000000001',
  account: 'me@example.com',
  kind: 'reply',
  route: 'reply:t1',
  threadId: 't1',
  inReplyTo: 'm1',
  to: 'tess@example.org',
  cc: '',
  bcc: '',
  subject: 'Re: Hi',
  html: '<p>Hello Tess</p>',
  attachments: [],
  sendId: 's-0000000000000001',
  open: true,
  modifiedAt: 0,
  ...over,
})

/** A backend that counts what it is asked, over memory. */
function counting() {
  const mem = memoryBackend()
  const saves: Draft[] = []
  const removes: string[] = []
  const backend: DraftBackend = {
    list: mem.list,
    save: async d => {
      saves.push(d)
      return mem.save(d)
    },
    remove: async id => {
      removes.push(id)
      return mem.remove(id)
    },
  }
  return { mem, saves, removes, backend }
}

describe('drafts: saved as the person types', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('saves a second after typing stops, once, as the draft is then', async () => {
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend })
    let now = draft({ html: '<p>H</p>' })
    for (const html of ['<p>He</p>', '<p>Hel</p>', '<p>Hello</p>']) {
      now = { ...now, html }
      drafts.change(now.id, () => now)
      await vi.advanceTimersByTimeAsync(400)
    }
    expect(saves).toHaveLength(0)
    now = { ...now, html: '<p>Hello!</p>' }
    await vi.advanceTimersByTimeAsync(1000)
    expect(saves.map(d => d.html)).toEqual(['<p>Hello!</p>'])
    expect(drafts.dirty).toBe(false)
  })

  it('saves at once when flushed: a window closing, or Mail quitting with several open', async () => {
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend })
    drafts.change('a-0000000000000001', () => draft({ id: 'a-0000000000000001' }))
    drafts.change('b-0000000000000001', () => draft({ id: 'b-0000000000000001' }))
    await drafts.flushAll()
    expect(saves.map(d => d.id).sort()).toEqual(['a-0000000000000001', 'b-0000000000000001'])
    // Nothing waits: the timers that were set save nothing more.
    await vi.advanceTimersByTimeAsync(5000)
    expect(saves).toHaveLength(2)
  })

  it('a window closing keeps its draft a moment later, unless it opens again (React remounting it)', async () => {
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend })
    const kept = vi.fn(() => {
      drafts.change('d-0000000000000001', () => draft({ open: false }))
      void drafts.flush('d-0000000000000001')
    })
    drafts.closing('d-0000000000000001', kept)
    drafts.opened('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(10)
    expect(kept).not.toHaveBeenCalled()
    drafts.closing('d-0000000000000001', kept)
    await vi.advanceTimersByTimeAsync(0)
    expect(kept).toHaveBeenCalledOnce()
    await vi.advanceTimersByTimeAsync(0)
    expect(saves.map(d => d.open)).toEqual([false])
  })

  it('quitting runs a closing that has not yet', async () => {
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend })
    drafts.closing('d-0000000000000001', () => drafts.change('d-0000000000000001', () => draft({ open: false })))
    await drafts.flushAll()
    expect(saves.map(d => d.open)).toEqual([false])
  })

  it('a discarded draft is deleted, and a save still on its way does not bring it back', async () => {
    let release: () => void = () => {}
    const mem = memoryBackend()
    const backend: DraftBackend = {
      ...mem,
      save: d => new Promise(resolve => (release = () => resolve(mem.save(d)))),
    }
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft())
    void drafts.flush('d-0000000000000001')
    const removed = drafts.remove('d-0000000000000001')
    release()
    await removed
    expect(mem.kept.size).toBe(0)
    expect(drafts.items).toEqual([])
  })

  it('lists what is saved, newest first, and drafts not open by account', async () => {
    const { backend } = counting()
    const drafts = createDrafts({ backend, delay: 0 })
    drafts.change('a-0000000000000001', () => draft({ id: 'a-0000000000000001', open: false }))
    await vi.advanceTimersByTimeAsync(5)
    drafts.change('b-0000000000000001', () => draft({ id: 'b-0000000000000001', open: false, account: 'work@example.com' }))
    await vi.advanceTimersByTimeAsync(5)
    drafts.change('c-0000000000000001', () => draft({ id: 'c-0000000000000001', open: true }))
    await vi.advanceTimersByTimeAsync(5)
    expect(closedDrafts(drafts.items, null).map(d => d.id)).toEqual(['b-0000000000000001', 'a-0000000000000001'])
    expect(closedDrafts(drafts.items, 'work@example.com').map(d => d.id)).toEqual(['b-0000000000000001'])
    // Opening one from Drafts lists it as open at once.
    drafts.opened('a-0000000000000001')
    expect(closedDrafts(drafts.items, null).map(d => d.id)).toEqual(['b-0000000000000001'])
  })
})

describe('drafts: opened again at start', () => {
  it('opens each draft that was open, once, and leaves the rest to Drafts', async () => {
    const mem = memoryBackend()
    await mem.save(draft({ id: 'a-0000000000000001', open: true }))
    await mem.save(draft({ id: 'b-0000000000000001', open: false }))
    await mem.save(draft({ id: 'c-0000000000000001', open: true }))
    const drafts = createDrafts({ backend: mem })
    const opened: string[] = []
    const once = { done: false }
    expect(await reopenDrafts(drafts, r => opened.push(r), once)).toBe(2)
    expect(opened.sort()).toEqual([draftRoute('a-0000000000000001'), draftRoute('c-0000000000000001')])
    expect(drafts.get('b-0000000000000001')?.open).toBe(false)
    // Hot reload asks again: nothing opens twice.
    expect(await reopenDrafts(drafts, r => opened.push(r), once)).toBe(0)
    expect(opened).toHaveLength(2)
  })

  it('tries again later when the service could not be reached, and then opens them', async () => {
    vi.useFakeTimers()
    try {
      const mem = memoryBackend()
      await mem.save(draft({ id: 'a-0000000000000001', open: true }))
      let away = true
      const drafts = createDrafts({ backend: { ...mem, list: () => (away ? Promise.reject(new Error('away')) : mem.list()) } })
      const opened: string[] = []
      const once = { done: false }
      expect(await reopenDrafts(drafts, r => opened.push(r), once)).toBe(0)
      expect(once.done).toBe(false)
      away = false
      await vi.advanceTimersByTimeAsync(5000)
      expect(opened).toEqual([draftRoute('a-0000000000000001')])
      expect(drafts.get('a-0000000000000001')).toBeDefined()
    } finally {
      vi.useRealTimers()
    }
  })

  it('reads a draft route', () => {
    expect(draftIdOf(draftRoute('d-1'))).toBe('d-1')
    expect(draftIdOf('reply:t1')).toBeNull()
    expect(draftIdOf('draft:')).toBeNull()
  })
})

describe('drafts: Send', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  /** Compose's Send: the draft saved as sent, still open, then the message into the Outbox, naming its draft. */
  const sendFrom = async (drafts: ReturnType<typeof createDrafts>, box: ReturnType<typeof createOutbox>, d: Draft) => {
    drafts.change(d.id, () => d)
    await drafts.flush(d.id)
    box.add({ message: { to: d.to, subject: d.subject, text: 'Hello', html: d.html, sendId: d.sendId!, draft: d.id }, route: d.route, toShown: d.to })
  }
  const watchSent = (drafts: ReturnType<typeof createDrafts>, box: ReturnType<typeof createOutbox>) =>
    box.watch(({ kind, item }) => kind === 'sent' && item.message.draft && void drafts.sent(item.message.draft))

  it('removes the draft only once the send succeeded', async () => {
    const mem = memoryBackend()
    const drafts = createDrafts({ backend: mem })
    const answers: SendResult[] = [{ sent: false, error: 'Gmail was too slow', uncertain: false }, { sent: true, id: 'gm1' }]
    const box = createOutbox({ send: async () => answers.shift()!, undoSeconds: 10 })
    watchSent(drafts, box)
    await sendFrom(drafts, box, draft())
    expect(mem.kept.has('d-0000000000000001')).toBe(true)
    await vi.advanceTimersByTimeAsync(10_000)
    // Not sent: kept, still open, to come back at the next start.
    expect(box.items[0]!.state.k).toBe('failed')
    expect(mem.kept.get('d-0000000000000001')?.open).toBe(true)
    box.retry(box.items[0]!.message.sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(box.items).toHaveLength(0)
    await vi.advanceTimersByTimeAsync(0)
    expect(mem.kept.size).toBe(0)
  })

  it('a crash between saving and sending: the draft comes back at start, with its send id, and goes once', async () => {
    const mem = memoryBackend()
    const before = createDrafts({ backend: mem })
    const box = createOutbox({ send: async () => ({ sent: true, id: 'gm1' }), undoSeconds: 10 })
    await sendFrom(before, box, draft())
    // Mail stops while the message waits for Undo: the Outbox was in the page, and is gone with it.
    await vi.advanceTimersByTimeAsync(3_000)

    const after = createDrafts({ backend: mem })
    const opened: string[] = []
    expect(await reopenDrafts(after, r => opened.push(r), { done: false })).toBe(1)
    const back = after.get(draftIdOf(opened[0]!)!)!
    expect(back.sendId).toBe('s-0000000000000001')
    expect(back.html).toBe('<p>Hello Tess</p>')

    const sent: string[] = []
    const box2 = createOutbox({ send: async m => (sent.push(m.sendId), { sent: true, id: 'gm1' }), undoSeconds: 10 })
    watchSent(after, box2)
    await sendFrom(after, box2, back)
    await vi.advanceTimersByTimeAsync(10_000)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent).toEqual(['s-0000000000000001'])
    expect(mem.kept.size).toBe(0)
  })
  it('a send whose answer was lost before Mail stopped: the draft that comes back is sent as a retry, looked for first', async () => {
    const mem = memoryBackend()
    const before = createDrafts({ backend: mem })
    // The send went, but Mail stopped before its answer (or the draft's deletion) came back.
    const box = createOutbox({ send: () => new Promise<SendResult>(() => {}), undoSeconds: 10 })
    await sendFrom(before, box, draft())
    await vi.advanceTimersByTimeAsync(10_000)

    const after = createDrafts({ backend: mem })
    const opened: string[] = []
    await reopenDrafts(after, r => opened.push(r), { done: false })
    const back = after.get(draftIdOf(opened[0]!)!)!
    const asked: Outgoing[] = []
    const box2 = createOutbox({ send: async m => (asked.push(m), { sent: true, id: 'gm1' }), undoSeconds: 10 })
    box2.add({ message: { to: back.to, subject: back.subject, text: 'Hello', html: back.html, sendId: back.sendId!, draft: back.id }, route: back.route, toShown: back.to, tries: triesBefore(back) })
    await vi.advanceTimersByTimeAsync(10_000)
    expect(asked.map(m => [m.sendId, m.retry])).toEqual([['s-0000000000000001', true]])
  })

  it('a reply opened again answers the message it answered when written, though its conversation is not loaded or has a newer message', () => {
    // Its conversation isn't in the mail loaded (archived, or not loaded yet at start): still sent as the reply it is.
    expect(answers(draft({ inReplyTo: 'm1' }).inReplyTo, undefined)).toBe('m1')
    // A newer message came in since: it still answers (and quotes) the one it was written to.
    expect(answers('m1', 'm2')).toBe('m1')
    // A reply written now, or one saved before its conversation had loaded: the conversation's as it is now.
    expect(answers(undefined, 'm2')).toBe('m2')
    expect(answers(null, 'm2')).toBe('m2')
    expect(answers(null, undefined)).toBeNull()
  })

  it('a draft never sent has no send id, and its first send is no retry', () => {
    expect(triesBefore(draft({ sendId: null }))).toBe(0)
    expect(triesBefore(undefined)).toBe(0)
  })
})

describe('drafts: Compose reads the draft when it is saved', () => {
  it('takes the body as the editor holds it then, not as it was at the last render (typing does not re-render Compose)', () => {
    const fields = { current: { ...draft(), html: undefined } as unknown as Omit<Draft, 'html' | 'sendId'> }
    let editor = '<p>H</p>'
    const read = liveDraft(fields, () => ({ html: editor, sendId: null }))
    editor = '<p>Hello Tess, see you at</p>'
    fields.current = { ...fields.current, subject: 'Re: Hi again' }
    expect(read()).toMatchObject({ html: '<p>Hello Tess, see you at</p>', subject: 'Re: Hi again' })
  })

  it('takes the send id as Send left it, though Compose has not rendered since (the draft saved at Send carries it)', () => {
    // Compose's last render was before Send was pressed: no send id then.
    const fields = { current: { ...draft({ sendId: null }), html: undefined, sendId: undefined } as unknown as Omit<Draft, 'html' | 'sendId'> }
    let pressedSend = false
    const read = liveDraft(fields, () => ({ html: '<p>Hello Tess</p>', sendId: pressedSend ? 's-0000000000000002' : null }))
    expect(read().sendId).toBeNull()
    pressedSend = true
    expect(read()).toMatchObject({ html: '<p>Hello Tess</p>', sendId: 's-0000000000000002' })
  })
})

describe('drafts: what is in one', () => {
  it('is blank with nothing written, whatever the editor leaves behind', () => {
    expect(isBlank(draft({ to: '', subject: '', html: '<p><br></p>' }))).toBe(true)
    expect(isBlank(draft({ to: '', subject: '', html: '<p>&nbsp;</p>' }))).toBe(true)
    expect(isBlank(draft({ to: '', subject: '', html: '<p>x</p>' }))).toBe(false)
    expect(isBlank(draft({ to: ' ', subject: 'Hi', html: '' }))).toBe(false)
    expect(isBlank(draft({ to: '', subject: '', html: '', attachments: ['f1'] }))).toBe(false)
  })

  it('reads its words from its HTML', () => {
    expect(textOf('<p>Hi &amp; bye</p><blockquote><p>On Monday,</p></blockquote>')).toBe('Hi & bye On Monday,')
  })
})

describe('drafts: the service', () => {
  it('lists, saves and deletes through /api/drafts', async () => {
    const calls: [string, RequestInit | undefined][] = []
    const fetcher = (async (url: string, init?: RequestInit) => {
      calls.push([url, init])
      if (init?.method === 'PUT') return new Response(JSON.stringify({ ...JSON.parse(String(init.body)), modifiedAt: 42 }), { status: 200 })
      return new Response(JSON.stringify({ drafts: [draft()] }), { status: 200 })
    }) as typeof fetch
    const service = serviceBackend(fetcher)
    expect(await service.list()).toEqual([draft()])
    expect((await service.save(draft()))?.modifiedAt).toBe(42)
    await service.remove('d-0000000000000001')
    expect(calls.map(([url, init]) => `${init?.method ?? 'GET'} ${url}`)).toEqual([
      'GET /api/drafts',
      'PUT /api/drafts/d-0000000000000001',
      'DELETE /api/drafts/d-0000000000000001',
    ])
    expect(calls[1]![1]!.headers).toEqual({ 'Content-Type': 'application/json' })
  })

  it('says a save was not kept, rather than throw, when the service refuses it or is away', async () => {
    expect(await serviceBackend((async () => new Response('{}', { status: 409 })) as typeof fetch).save(draft())).toBeNull()
    expect(await serviceBackend((async () => Promise.reject(new Error('away'))) as typeof fetch).save(draft())).toBeNull()
  })
})
