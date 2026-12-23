import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { asWritten, closedDrafts, createDrafts, draftFromElsewhere, draftIdOf, draftRoute, isBlank, isDraft, liveDraft, memoryBackend, MOST_DRAFT_BYTES, NotSavedYet, overLimit, reopenDrafts, sameDraftRoutes, sameOnlyThroughAdopt, serverDraftOf, serverDraftRoute, serviceBackend, storageCopies, textHtml, textOf, TooLarge, triesBefore } from './drafts'
import { fromAccount } from './compose'
import type { Draft, DraftBackend, LocalCopies } from './drafts'
import { createOutbox } from './outbox'
import type { Outgoing, SendResult } from './source'

const draft = (over: Partial<Draft> = {}): Draft => ({
  id: 'd-0000000000000001',
  rev: 1,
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

/** A draft as copied here: when, as the page copies it. */
const copied = (over: Partial<Draft> = {}): Draft => draft({ modifiedAt: Date.now(), ...over })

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

  it('saves every five seconds while typing never stops, so a page that dies loses no more', async () => {
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend })
    let typed = 0
    const type = () => drafts.change('d-0000000000000001', () => draft({ html: `<p>${typed}</p>` }))
    for (; typed < 120; typed++) {
      type()
      await vi.advanceTimersByTimeAsync(100)
    }
    expect(saves.map(d => d.html)).toEqual(['<p>49</p>', '<p>99</p>'])
    // A pause, then more: five seconds from the first change not saved, not from the last save.
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves).toHaveLength(3)
    type()
    await vi.advanceTimersByTimeAsync(900)
    expect(saves).toHaveLength(3)
    await vi.advanceTimersByTimeAsync(100)
    expect(saves).toHaveLength(4)
  })

  it('a draft saved at once (Send, its window closing) is copied here until the service answers: the page may die first', async () => {
    const store = storage()
    const copies = storageCopies(() => store)
    let answer = (_: Draft) => {}
    const drafts = createDrafts({ backend: { ...memoryBackend(), save: d => new Promise(resolve => (answer = () => resolve(d))) }, copies })
    // The service is slow with the save before it, so Send's own hasn't left the page.
    drafts.change('d-0000000000000001', () => draft({ html: '<p>first</p>', sendId: null }))
    await vi.advanceTimersByTimeAsync(1000)
    const before = answer
    drafts.change('d-0000000000000001', () => draft({ html: '<p>first, and last</p>', sendId: 's-0000000000000001' }))
    void drafts.flush('d-0000000000000001')
    expect(copies.list()).toMatchObject([{ html: '<p>first, and last</p>', sendId: 's-0000000000000001', rev: 2 }])
    before(draft({}))
    await vi.advanceTimersByTimeAsync(0)
    expect(copies.list()).toHaveLength(1)
    answer(draft({}))
    await vi.advanceTimersByTimeAsync(0)
    expect(copies.list()).toEqual([])
  })

  it('the copy of a draft saved at once goes in every ending, and never undoes what came after it', async () => {
    const id = 'd-0000000000000001'
    const sent = draft({ html: '<p>as sent</p>', sendId: 's-0000000000000001' })
    /** Send pressed, the service not answering yet: its answers are the test's. */
    const pressed = async () => {
      const store = storage()
      const copies = storageCopies(() => store)
      const answers: ((d: Draft | null) => void)[] = []
      const asked: Draft[] = []
      const drafts = createDrafts({ backend: { ...memoryBackend(), save: d => new Promise(resolve => (asked.push(d), answers.push(resolve))) }, copies })
      drafts.change(id, () => sent)
      void drafts.flush(id)
      expect(copies.list()).toHaveLength(1)
      await vi.advanceTimersByTimeAsync(0)
      return { copies, drafts, asked, answer: async (d: Draft | null) => (answers.shift()!(d), vi.advanceTimersByTimeAsync(0)) }
    }
    const refused = await pressed()
    await refused.answer(null)
    expect(refused.copies.list()).toEqual([])

    for (const how of ['sent', 'remove'] as const) {
      const gone = await pressed()
      void gone.drafts[how](id)
      expect(gone.copies.list(), how).toEqual([])
      await gone.answer(gone.asked[0]!)
      expect(gone.copies.list(), how).toEqual([])
    }

    // A newer one kept already, saying something else: what this page shows is saved above it.
    const conflict = await pressed()
    await conflict.answer({ ...sent, rev: 7, html: '<p>written elsewhere</p>' })
    expect(conflict.asked.at(-1)).toMatchObject({ rev: 8, html: '<p>as sent</p>', sendId: sent.sendId })
    await conflict.answer(conflict.asked.at(-1)!)
    expect(conflict.copies.list()).toEqual([])

    // Undo Send, then edited and closed: the newer words are the copy, whichever is answered first.
    const edited = await pressed()
    edited.drafts.change(id, () => ({ ...sent, html: '<p>edited</p>', open: false }))
    void edited.drafts.flush(id)
    expect(edited.copies.list()).toMatchObject([{ rev: 2, html: '<p>edited</p>' }])
    await edited.answer(edited.asked[0]!)
    expect(edited.copies.list()).toMatchObject([{ rev: 2, html: '<p>edited</p>' }])
    await edited.answer(edited.asked[1]!)
    expect(edited.copies.list()).toEqual([])
  })

  it('a draft too big for the page’s storage, or storage refused, is still saved by the service', async () => {
    const full = { ...storage(), setItem: () => { throw new DOMException('full', 'QuotaExceededError') } } as Storage
    const { saves, backend } = counting()
    const drafts = createDrafts({ backend, copies: storageCopies(() => full) })
    drafts.change('d-0000000000000001', () => draft({}))
    await drafts.flush('d-0000000000000001')
    expect(saves).toHaveLength(1)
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
    expect(asWritten(draft({ inReplyTo: 'm1' }).inReplyTo, undefined)).toBe('m1')
    // A newer message came in since: it still answers (and quotes) the one it was written to.
    expect(asWritten('m1', 'm2')).toBe('m1')
    // A reply written now, or one saved before its conversation had loaded: the conversation's as it is now.
    expect(asWritten(undefined, 'm2')).toBe('m2')
    expect(asWritten(null, 'm2')).toBe('m2')
    expect(asWritten(null, undefined)).toBeNull()
  })

  it('a reply opened again goes from the account it was written from, though its conversation now says another', () => {
    const senders = ['me@example.com', 'me@work.example']
    const from = (kept: string | null, live: string | undefined) =>
      fromAccount({ replying: true, threadAccount: asWritten(kept, live), chosen: kept, startFrom: null, senders })
    expect(from('me@example.com', 'me@work.example')).toBe('me@example.com')
    // Its conversation not loaded: still the account it was written from.
    expect(from('me@example.com', undefined)).toBe('me@example.com')
    // Saved before any account was known: the conversation's.
    expect(from(null, 'me@work.example')).toBe('me@work.example')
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
    const read = liveDraft(fields, () => ({ html: editor, attachments: [], sendId: null }))
    editor = '<p>Hello Tess, see you at</p>'
    fields.current = { ...fields.current, subject: 'Re: Hi again' }
    expect(read()).toMatchObject({ html: '<p>Hello Tess, see you at</p>', subject: 'Re: Hi again' })
  })

  it('takes the send id as Send left it, though Compose has not rendered since (the draft saved at Send carries it)', () => {
    // Compose's last render was before Send was pressed: no send id then.
    const fields = { current: { ...draft({ sendId: null }), html: undefined, sendId: undefined } as unknown as Omit<Draft, 'html' | 'sendId'> }
    let pressedSend = false
    const read = liveDraft(fields, () => ({ html: '<p>Hello Tess</p>', attachments: [], sendId: pressedSend ? 's-0000000000000002' : null }))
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

/** localStorage as the page has it, in memory. */
function storage(): Storage {
  const m = new Map<string, string>()
  return {
    get length() {
      return m.size
    },
    key: (i: number) => [...m.keys()][i] ?? null,
    getItem: (k: string) => m.get(k) ?? null,
    setItem: (k: string, v: string) => void m.set(k, v),
    removeItem: (k: string) => void m.delete(k),
    clear: () => m.clear(),
  }
}

/** A backend over memory that can be away (its saves and removals reject, as the service's do) or refuse (409). */
function flaky() {
  const mem = memoryBackend()
  const state = { away: true, refuse: false, hang: false }
  const saves: string[] = []
  const removes: [string, number | undefined][] = []
  const backend: DraftBackend = {
    list: () => (state.away ? Promise.reject(new NotSavedYet('away')) : mem.list()),
    save: d => {
      saves.push(d.html)
      if (state.hang) return new Promise(() => {})
      if (state.refuse) return Promise.resolve(null)
      return state.away ? Promise.reject(new NotSavedYet('away')) : mem.save(d)
    },
    remove: (id, rev) => {
      removes.push([id, rev])
      return state.away ? Promise.reject(new NotSavedYet('away')) : mem.remove(id, rev)
    },
  }
  return { mem, state, saves, removes, backend }
}

describe('drafts: the service away', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('a save that failed stays waiting and is tried again (1 s, 2 s, 5 s, then every 10 s), saving the latest text once the service is back', async () => {
    const { mem, state, saves, backend } = flaky()
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    let now = draft({ html: '<p>Hello</p>' })
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    expect(saves).toEqual(['<p>Hello</p>'])
    expect(drafts.dirty).toBe(true)
    const shownAt = drafts.get(now.id)!.modifiedAt
    // Kept here meanwhile.
    expect(storageCopies(() => store).list().map(d => d.html)).toEqual(['<p>Hello</p>'])
    await vi.advanceTimersByTimeAsync(1000)
    await vi.advanceTimersByTimeAsync(2000)
    await vi.advanceTimersByTimeAsync(5000)
    expect(saves).toHaveLength(4)
    await vi.advanceTimersByTimeAsync(10_000)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(saves).toHaveLength(6)
    // Trying again is no change: Drafts still shows when it was last changed.
    expect(drafts.get(now.id)!.modifiedAt).toBe(shownAt)
    // Typed on while it is away; then it comes back.
    now = { ...now, html: '<p>Hello Tess, see you Friday</p>' }
    state.away = false
    await vi.advanceTimersByTimeAsync(10_000)
    expect(mem.kept.get(now.id)?.html).toBe('<p>Hello Tess, see you Friday</p>')
    expect(drafts.dirty).toBe(false)
    expect(store.length).toBe(0)
    // Saved: nothing more is tried.
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves).toHaveLength(7)
  })

  it('a save refused for good (its message sent: 409) is not tried again', async () => {
    const { state, saves, backend } = flaky()
    state.away = false
    state.refuse = true
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves).toHaveLength(1)
    expect(drafts.dirty).toBe(false)
    expect(store.length).toBe(0)
  })

  it('a draft discarded while the service is away is not tried again, and its copy goes (its Discard noted instead)', async () => {
    const { saves, backend } = flaky()
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await vi.advanceTimersByTimeAsync(1000)
    expect(store.length).toBe(1)
    void drafts.remove('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves).toHaveLength(1)
    expect(storageCopies(() => store).list()).toEqual([])
    expect(storageCopies(() => store).removals()).toEqual([{ id: 'd-0000000000000001', rev: 1 }])
  })

  it('a Discard the service missed is tried again (1 s, 2 s, 5 s, then every 10 s) and made once it is back', async () => {
    const { mem, state, removes, backend } = flaky()
    state.away = false
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await drafts.flush('d-0000000000000001')
    expect(mem.kept.size).toBe(1)
    state.away = true
    await drafts.remove('d-0000000000000001')
    expect(removes).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(1000)
    await vi.advanceTimersByTimeAsync(2000)
    await vi.advanceTimersByTimeAsync(5000)
    expect(removes).toHaveLength(4)
    expect(mem.kept.size).toBe(1)
    state.away = false
    await vi.advanceTimersByTimeAsync(10_000)
    expect(removes).toEqual(Array(5).fill(['d-0000000000000001', 1]))
    expect(mem.kept.size).toBe(0)
    expect(store.length).toBe(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(removes).toHaveLength(5)
  })

  it('a Discard the service missed before Mail quit is made at the next start, before anything is listed', async () => {
    const { mem, state, backend } = flaky()
    state.away = false
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft({ open: false }))
    await drafts.flush('d-0000000000000001')
    state.away = true
    await drafts.remove('d-0000000000000001')
    await expect(drafts.flushAll()).resolves.toEqual([])

    state.away = false
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    expect(await next.load()).toEqual([])
    expect(mem.kept.size).toBe(0)
    expect(store.length).toBe(0)
    // Gone for good: the version kept before can't make it again.
    expect(await mem.save(draft({ rev: 1 }))).toBeNull()
  })

  it('a Discard the service missed, then Undo: the draft is kept, above the revision the Discard named, and stays', async () => {
    const { mem, state, removes, backend } = flaky()
    state.away = false
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await drafts.flush('d-0000000000000001')
    state.away = true
    await drafts.remove('d-0000000000000001')
    drafts.change('d-0000000000000001', () => draft({ open: false }))
    state.away = false
    await vi.advanceTimersByTimeAsync(60_000)
    expect(removes).toHaveLength(1)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
    expect(drafts.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
    expect(storageCopies(() => store).removals()).toEqual([])
    // And at the next start it is listed.
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    expect((await next.load()).map(d => d.id)).toEqual(['d-0000000000000001'])
  })

  it('Discard, Undo and Discard again while away: the first Discard answered late leaves the second noted and tried at its own revision', async () => {
    const mem = memoryBackend()
    await mem.save(draft())
    const asked: number[] = []
    const answers: Array<(ok: boolean) => void> = []
    const backend: DraftBackend = {
      ...mem,
      save: () => Promise.reject(new NotSavedYet('away')),
      remove: (id, rev) => {
        asked.push(rev ?? 0)
        return new Promise((resolve, reject) => answers.push(ok => (ok ? void mem.remove(id, rev).then(resolve) : reject(new NotSavedYet('away')))))
      },
    }
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    await drafts.load()
    void drafts.remove('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    drafts.change('d-0000000000000001', () => draft({ open: false }))
    void drafts.flush('d-0000000000000001')
    void drafts.remove('d-0000000000000001')
    // The first Discard's answer: away. It arms no retry of its own.
    answers[0]!(false)
    await vi.advanceTimersByTimeAsync(0)
    expect(asked).toEqual([1, 2])
    expect(storageCopies(() => store).removals()).toEqual([{ id: 'd-0000000000000001', rev: 2 }])
    answers[1]!(false)
    await vi.advanceTimersByTimeAsync(1000)
    expect(asked).toEqual([1, 2, 2])
    answers[2]!(true)
    await vi.advanceTimersByTimeAsync(0)
    expect(storageCopies(() => store).removals()).toEqual([])
    expect(mem.kept.size).toBe(0)
    await vi.advanceTimersByTimeAsync(60_000)
    expect(asked).toHaveLength(3)
  })

  it('a first Discard answered after a second was noted leaves the second\'s note', () => {
    const store = storage()
    const copies = storageCopies(() => store)
    copies.putRemoval('d-0000000000000001', 2)
    copies.removeRemoval('d-0000000000000001', 1)
    expect(copies.removals()).toEqual([{ id: 'd-0000000000000001', rev: 2 }])
    copies.removeRemoval('d-0000000000000001', 2)
    expect(copies.removals()).toEqual([])
  })

  it('a damaged Discard note is dropped unread, and notes are not taken for copies', () => {
    const store = storage()
    store.setItem('mail.draftRemoval:a-0000000000000001', '{')
    store.setItem('mail.draftRemoval:b-0000000000000001', '{"rev":-1}')
    store.setItem('mail.draftRemoval:c-0000000000000001', '{"rev":1.5}')
    store.setItem('mail.draftRemoval:', '{"rev":1}')
    store.setItem('mail.draftRemoval:d-0000000000000001', '{"rev":3}')
    const copies = storageCopies(() => store)
    expect(copies.list()).toEqual([])
    expect(copies.removals()).toEqual([{ id: 'd-0000000000000001', rev: 3 }])
    expect(store.length).toBe(1)
  })

  it('loading again while a noted Discard waits to be tried again asks the service once', async () => {
    const { state, removes, backend } = flaky()
    const store = storage()
    storageCopies(() => store).putRemoval('d-0000000000000001', 2)
    const listing: DraftBackend = { ...backend, list: async () => [] }
    const next = createDrafts({ backend: listing, copies: storageCopies(() => store) })
    await next.load()
    await next.load()
    expect(removes).toEqual([['d-0000000000000001', 2]])
    state.away = false
    await vi.advanceTimersByTimeAsync(1000)
    expect(removes).toHaveLength(2)
    expect(store.length).toBe(0)
  })

  it('a Discard on its way when Undo is pressed lands first; the Undo is saved above it', async () => {
    const mem = memoryBackend()
    let answer: (ok: boolean) => void = () => {}
    const backend: DraftBackend = {
      ...mem,
      remove: (id, rev) => new Promise((resolve, reject) => (answer = ok => (ok ? void mem.remove(id, rev).then(resolve) : reject(new NotSavedYet('away'))))),
    }
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await drafts.flush('d-0000000000000001')
    const removed = drafts.remove('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    drafts.change('d-0000000000000001', () => draft({ open: false }))
    const undone = drafts.flush('d-0000000000000001')
    answer(false)
    await removed
    await undone
    await vi.advanceTimersByTimeAsync(60_000)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
    expect(store.length).toBe(0)
  })

  it('quitting with the service away keeps the text here, says which drafts, and saves it at the next start', async () => {
    const { mem, state, backend } = flaky()
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    const typed = draft({ html: '<p>Hello Tess, the plan for Friday</p>' })
    drafts.change(typed.id, () => typed)
    await expect(drafts.flushAll()).resolves.toEqual([typed.id])
    expect(storageCopies(() => store).list().map(d => d.html)).toEqual([typed.html])

    // The next start, the service back: the draft opens again as it was typed, and the service has it.
    state.away = false
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    const opened: string[] = []
    expect(await reopenDrafts(next, r => opened.push(r), { done: false })).toBe(1)
    expect(opened).toEqual([draftRoute(typed.id)])
    expect(next.get(typed.id)?.html).toBe(typed.html)
    await vi.advanceTimersByTimeAsync(0)
    expect(mem.kept.get(typed.id)?.html).toBe(typed.html)
    expect(store.length).toBe(0)
  })

  it('quitting with a service that does not answer: the text is copied before the save is asked for', async () => {
    const { state, backend } = flaky()
    state.away = false
    state.hang = true
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    const typed = draft({ html: '<p>Typed just before quitting</p>' })
    drafts.change(typed.id, () => typed)
    void drafts.flushAll()
    expect(storageCopies(() => store).list().map(d => d.html)).toEqual([typed.html])
  })

  it('a slow save failing after a newer one was asked for leaves no older copy to overwrite the newer one at the next start', async () => {
    const mem = memoryBackend()
    const answers: Array<(ok: boolean) => void> = []
    const backend: DraftBackend = {
      list: mem.list,
      save: d =>
        new Promise((resolve, reject) => answers.push(ok => (ok ? void mem.save(d).then(resolve) : reject(new NotSavedYet('away'))))),
      remove: mem.remove,
    }
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    let now = draft({ html: '<p>Hello</p>' })
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    // Typed on while the first save waits: the newer save is read, and waits behind it.
    now = { ...now, html: '<p>Hello Tess, see you Friday</p>' }
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    answers[0]!(false)
    await vi.advanceTimersByTimeAsync(0)
    answers[1]!(true)
    await vi.advanceTimersByTimeAsync(0)
    expect(mem.kept.get(now.id)?.html).toBe(now.html)
    // Mail stops here without a quit's save (a crash): what is copied must not be older than what the service has.
    expect(storageCopies(() => store).list().map(d => d.html)).not.toContain('<p>Hello</p>')
  })

  it('a copy no newer than the service\'s draft is dropped at start: the service had it after all, its answer lost', async () => {
    const { mem, state, backend } = flaky()
    state.away = false
    await mem.save(draft({ rev: 3, html: '<p>Hello Tess, see you Friday</p>' }))
    const store = storage()
    storageCopies(() => store).put(copied({ rev: 2, html: '<p>Hello</p>' }))
    storageCopies(() => store).put(copied({ id: 'e-0000000000000001', rev: 3, html: '<p>Same</p>' }))
    await mem.save(draft({ id: 'e-0000000000000001', rev: 3, html: '<p>Same</p>' }))
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    await next.load()
    await vi.advanceTimersByTimeAsync(0)
    expect(next.get('d-0000000000000001')?.html).toBe('<p>Hello Tess, see you Friday</p>')
    expect(mem.kept.get('d-0000000000000001')?.html).toBe('<p>Hello Tess, see you Friday</p>')
    expect(store.length).toBe(0)
    expect(next.dirty).toBe(false)
  })

  it('a copy newer than the service\'s is merged at start, saved, and the draft goes on from there', async () => {
    const { mem, state, backend } = flaky()
    state.away = false
    await mem.save(draft({ rev: 3, html: '<p>Hello</p>' }))
    const store = storage()
    storageCopies(() => store).put(copied({ rev: 5, html: '<p>Hello Tess, see you Friday</p>' }))
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    await next.load()
    expect(next.get('d-0000000000000001')?.html).toBe('<p>Hello Tess, see you Friday</p>')
    await vi.advanceTimersByTimeAsync(0)
    // Saved at its own revision.
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ html: '<p>Hello Tess, see you Friday</p>', rev: 5 })
    expect(store.length).toBe(0)
    // Typed on: the next version is newer still.
    next.change('d-0000000000000001', () => draft({ html: '<p>Hello Tess, see you Friday at 6</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ html: '<p>Hello Tess, see you Friday at 6</p>', rev: 6 })
  })

  it('a draft opened again goes on from its revision, so its next save is kept', async () => {
    const mem = memoryBackend()
    await mem.save(draft({ rev: 41, html: '<p>Hello</p>', open: false }))
    const drafts = createDrafts({ backend: mem })
    await drafts.load()
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Hello again</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ html: '<p>Hello again</p>', rev: 42 })
  })

  it('a retry saves the draft as it is then, as a newer revision than the try that failed', async () => {
    const { mem, state, backend } = flaky()
    const sent: Draft[] = []
    const watching: DraftBackend = { ...backend, save: d => (sent.push(d), backend.save(d)) }
    const drafts = createDrafts({ backend: watching, copies: storageCopies(() => storage()) })
    let now = draft({ html: '<p>Hello</p>' })
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    now = { ...now, html: '<p>Hello Tess</p>' }
    state.away = false
    await vi.advanceTimersByTimeAsync(1000)
    expect(sent.map(d => [d.rev, d.html])).toEqual([
      [1, '<p>Hello</p>'],
      [2, '<p>Hello Tess</p>'],
    ])
    expect(mem.kept.get(now.id)).toMatchObject({ rev: 2, html: '<p>Hello Tess</p>' })
  })

  it('a save answered with a newer version it doesn\'t show (one it never knew) saves what it shows above it', async () => {
    const mem = memoryBackend()
    const answers: Array<() => void> = []
    const backend: DraftBackend = { ...mem, save: d => new Promise(resolve => answers.push(() => void mem.save(d).then(resolve))) }
    const drafts = createDrafts({ backend })
    // A version this page never knew (another window, a run before) is kept already.
    await mem.save(draft({ rev: 2, html: '<p>Elsewhere</p>' }))
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Shown</p>' }))
    void drafts.flush('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    answers[0]!()
    await vi.advanceTimersByTimeAsync(0)
    // Never shown the other version: the page's goes again, above it.
    expect(drafts.get('d-0000000000000001')?.html).toBe('<p>Shown</p>')
    answers[1]!()
    await vi.advanceTimersByTimeAsync(0)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 3, html: '<p>Shown</p>' })
    // And the page's next version is newer still.
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Newest</p>' }))
    void drafts.flush('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    answers[2]!()
    await vi.advanceTimersByTimeAsync(0)
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 4, html: '<p>Newest</p>' })
  })

  it('a copy for an account signed out since is dropped at start, not saved', async () => {
    const { mem, state, backend } = flaky()
    state.away = false
    const store = storage()
    storageCopies(() => store).put(copied({ account: 'gone@example.com', html: '<p>For a signed-out account</p>' }))
    storageCopies(() => store).put(copied({ id: 'n-0000000000000001', account: null, html: '<p>No account chosen yet</p>' }))
    storageCopies(() => store).put(copied({ id: 'm-0000000000000001', account: 'Me@Example.com', html: '<p>Mine</p>' }))
    const next = createDrafts({ backend, copies: storageCopies(() => store), accounts: async () => ['me@example.com'] })
    await next.load()
    await vi.advanceTimersByTimeAsync(0)
    expect(next.get('d-0000000000000001')).toBeUndefined()
    expect([...mem.kept.keys()].sort()).toEqual(['m-0000000000000001', 'n-0000000000000001'])
    expect(store.length).toBe(0)
  })

  it('copies are unread until the drafts are read at start, and none after, whatever became of each', async () => {
    const store = storage()
    const copies = storageCopies(() => store)
    const mem = memoryBackend()
    await mem.save(draft({ id: 'd-0000000000000002', rev: 5 }))
    copies.put(copied({ id: 'd-0000000000000001', rev: 2 }))
    copies.put(copied({ id: 'd-0000000000000002', rev: 3 }))
    copies.put(copied({ id: 'd-0000000000000003', rev: 2, account: 'gone@example.com' }))
    copies.put(copied({ id: 'd-0000000000000004', rev: 2 }))
    copies.putRemoval('d-0000000000000004', 2)
    let away = true
    const no = () => Promise.reject(new Error('away'))
    const next = createDrafts({ backend: { ...mem, save: no, remove: no, list: () => (away ? no() : mem.list()) }, copies, accounts: async () => ['me@example.com'] })
    const unread = () => next.unread.map(d => d.id).sort()
    expect(unread()).toEqual(['d-0000000000000001', 'd-0000000000000002', 'd-0000000000000003', 'd-0000000000000004'])
    // Not read: they stay so, but for the one discarded.
    await expect(next.load()).rejects.toThrow('away')
    expect(unread()).toEqual(['d-0000000000000001', 'd-0000000000000002', 'd-0000000000000003'])
    away = false
    await next.load()
    expect(unread()).toEqual([])
    // The one the service still didn't take is told by its save instead.
    await expect(next.flushAll()).resolves.toEqual(['d-0000000000000001'])
  })

  it('a copy refused for good at start (its account signed out) is dropped from the list too', async () => {
    const { state, backend } = flaky()
    state.away = false
    state.refuse = true
    const store = storage()
    storageCopies(() => store).put(copied({ html: '<p>Refused</p>' }))
    // The accounts couldn't be read: the service decides, and refuses it.
    const next = createDrafts({ backend, copies: storageCopies(() => store), accounts: async () => null })
    // Asked before it is listed, so it never shows (nor opens in a window) only to go.
    expect(await next.load()).toEqual([])
    expect(next.get('d-0000000000000001')).toBeUndefined()
    expect(next.items).toEqual([])
    expect(store.length).toBe(0)
    expect(next.dirty).toBe(false)
  })

  it('drops a copy that is not a whole draft, whatever is wrong with it', () => {
    const store = storage()
    const whole = draft()
    const bad: Record<string, unknown> = {
      'not JSON': '{',
      'not an object': '"text"',
      'an array': '[]',
      'no revision': JSON.stringify({ ...whole, rev: undefined }),
      'a revision of 0': JSON.stringify({ ...whole, rev: 0 }),
      'a fractional revision': JSON.stringify({ ...whole, rev: 1.5 }),
      'another id': JSON.stringify({ ...whole, id: 'x-0000000000000001' }),
      'a kind Compose has not': JSON.stringify({ ...whole, kind: 'other' }),
      'a field of the wrong type': JSON.stringify({ ...whole, to: 7 }),
      'a missing field': JSON.stringify({ ...whole, subject: undefined }),
      'files not ids': JSON.stringify({ ...whole, attachments: [1] }),
      'open not true or false': JSON.stringify({ ...whole, open: 'yes' }),
      'no time': JSON.stringify({ ...whole, modifiedAt: null }),
    }
    for (const [i, value] of Object.values(bad).entries()) {
      const id = `b-${String(i).padStart(16, '0')}`
      const v = String(value).replace('"d-0000000000000001"', JSON.stringify(id))
      store.setItem(`mail.draftCopy:${id}`, v)
    }
    store.setItem('mail.draftCopy:d-0000000000000001', JSON.stringify(whole))
    store.setItem('something.else', 'kept')
    expect(storageCopies(() => store).list()).toEqual([whole])
    expect(store.length).toBe(2)
    expect(store.getItem('something.else')).toBe('kept')
  })

  it('quitting with the service there leaves no copy', async () => {
    const { state, backend } = flaky()
    state.away = false
    const store = storage()
    const drafts = createDrafts({ backend, copies: storageCopies(() => store) })
    drafts.change('d-0000000000000001', () => draft())
    await expect(drafts.flushAll()).resolves.toEqual([])
    expect(store.length).toBe(0)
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
    await service.remove('d-0000000000000001', 3)
    expect(calls.map(([url, init]) => `${init?.method ?? 'GET'} ${url}`)).toEqual([
      'GET /api/drafts',
      'PUT /api/drafts/d-0000000000000001',
      'DELETE /api/drafts/d-0000000000000001?rev=3',
    ])
    expect(calls[1]![1]!.headers).toEqual({ 'Content-Type': 'application/json' })
  })

  it('says a save was refused for good (sent, gone) with null, and one to try again (away, failing) by rejecting', async () => {
    const answering = (status: number) => serviceBackend((async () => new Response('{}', { status })) as typeof fetch)
    for (const status of [409, 422, 404, 410, 400]) expect(await answering(status).save(draft())).toBeNull()
    for (const status of [500, 503, 408, 429]) await expect(answering(status).save(draft())).rejects.toBeInstanceOf(NotSavedYet)
    await expect(serviceBackend((async () => Promise.reject(new Error('away'))) as typeof fetch).save(draft())).rejects.toBeInstanceOf(NotSavedYet)
  })

  it('says a removal was answered (removed, or nothing there) by resolving, and one to try again by rejecting', async () => {
    const answering = (status: number) => serviceBackend((async () => new Response('{}', { status })) as typeof fetch)
    for (const status of [200, 404, 409, 410]) await expect(answering(status).remove('d-0000000000000001', 1)).resolves.toBeUndefined()
    for (const status of [500, 503, 408, 429]) await expect(answering(status).remove('d-0000000000000001', 1)).rejects.toBeInstanceOf(NotSavedYet)
    await expect(serviceBackend((async () => Promise.reject(new Error('away'))) as typeof fetch).remove('d-0000000000000001', 1)).rejects.toBeInstanceOf(NotSavedYet)
  })

  it('gives up waiting for a service that does not answer, so the save is tried again', async () => {
    const asked: RequestInit[] = []
    const hung = (async (_url: string, init: RequestInit) => {
      asked.push(init)
      return new Promise((_, reject) => init.signal?.addEventListener('abort', () => reject(init.signal?.reason)))
    }) as unknown as typeof fetch
    const saving = serviceBackend(hung).save(draft())
    expect(asked[0]!.signal).toBeInstanceOf(AbortSignal)
    asked[0]!.signal!.dispatchEvent(new Event('abort'))
    await expect(saving).rejects.toBeInstanceOf(NotSavedYet)
  })
})

describe('drafts: too large to keep (#445)', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  /** A backend over memory that takes no draft saying "BIG", as the service takes none over its limit. */
  function sized() {
    const counted = counting()
    const backend: DraftBackend = {
      ...counted.backend,
      save: async d => {
        counted.saves.push(d)
        if (d.html.includes('BIG')) throw new TooLarge()
        return counted.mem.save(d)
      },
    }
    return { ...counted, backend }
  }

  it('stays listed as written, named by flushAll, and isn’t tried again until it changes; once it fits it is saved', async () => {
    const { saves, mem, backend } = sized()
    const store = storage()
    const copies = storageCopies(() => store)
    const drafts = createDrafts({ backend, copies })
    let told = 0
    drafts.subscribe(() => told++)
    let now = draft({ html: '<p>BIG</p>' })
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    expect(drafts.tooLarge(now.id)).toBe(true)
    expect(drafts.tooLargeIds).toEqual([now.id])
    expect(drafts.items.map(d => d.html)).toEqual(['<p>BIG</p>'])
    expect(told).toBeGreaterThan(0)
    // Not kept here either: the next start would only be refused it again.
    expect(copies.list()).toEqual([])
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves).toHaveLength(1)
    await expect(drafts.flushAll()).resolves.toEqual([now.id])
    expect(saves).toHaveLength(1)
    // Shortened: saved, and no longer too large.
    now = { ...now, html: '<p>Short</p>' }
    drafts.change(now.id, () => now)
    await vi.advanceTimersByTimeAsync(1000)
    expect(drafts.tooLarge(now.id)).toBe(false)
    expect(mem.kept.get(now.id)?.html).toBe('<p>Short</p>')
    await expect(drafts.flushAll()).resolves.toEqual([])
  })

  it('is no longer too large once discarded', async () => {
    const { backend } = sized()
    const drafts = createDrafts({ backend })
    drafts.change(draft().id, () => draft({ html: '<p>BIG</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    await drafts.remove(draft().id)
    expect(drafts.tooLarge(draft().id)).toBe(false)
    await expect(drafts.flushAll()).resolves.toEqual([])
  })

  it('closed anyway, the version the service keeps stays, closed; with none kept it goes', async () => {
    const { mem, backend } = sized()
    const drafts = createDrafts({ backend })
    const id = draft().id
    drafts.change(id, () => draft({ html: '<p>Kept</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    drafts.change(id, () => draft({ html: '<p>BIG</p>', open: false }))
    await drafts.flush(id)
    expect(drafts.tooLarge(id)).toBe(true)
    await drafts.leaveUnsaved(id)
    expect(drafts.tooLarge(id)).toBe(false)
    expect(drafts.items.map(d => [d.html, d.open])).toEqual([['<p>Kept</p>', false]])
    expect(mem.kept.get(id)).toMatchObject({ html: '<p>Kept</p>', open: false })

    const other = 'd-0000000000000002'
    drafts.change(other, () => draft({ id: other, html: '<p>BIG</p>' }))
    await drafts.flush(other)
    await drafts.leaveUnsaved(other)
    expect(drafts.items.map(d => d.id)).toEqual([id])
    expect(mem.kept.has(other)).toBe(false)
  })

  it('closed anyway with the service away, it leaves the list; the version the service has comes back at the next start, open', async () => {
    const { mem, backend } = sized()
    let away = false
    const drafts = createDrafts({ backend: { ...backend, list: () => (away ? Promise.reject(new Error('away')) : backend.list()) } })
    const id = draft().id
    drafts.change(id, () => draft({ html: '<p>Kept</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    drafts.change(id, () => draft({ html: '<p>BIG</p>', open: false }))
    await drafts.flush(id)
    away = true
    await drafts.leaveUnsaved(id)
    expect(drafts.items).toEqual([])
    expect(drafts.tooLargeIds).toEqual([])
    // Not marked closed: the service wasn't asked what it has.
    expect(mem.kept.get(id)).toMatchObject({ html: '<p>Kept</p>', open: true })
    expect((await createDrafts({ backend }).load()).map(d => [d.html, d.open])).toEqual([['<p>Kept</p>', true]])
  })

  it('isn’t let go when it isn’t too large', async () => {
    const { backend } = sized()
    const drafts = createDrafts({ backend })
    drafts.change(draft().id, () => draft())
    await drafts.flush(draft().id)
    await drafts.leaveUnsaved(draft().id)
    expect(drafts.items.map(d => d.html)).toEqual(['<p>Hello Tess</p>'])
  })

  it('an earlier copy kept here, the service away, stays when a version too large follows: a crash keeps its words', async () => {
    // The made-up mail's backend keeps to the service's limit itself.
    const { mem, backend } = counting()
    const BIG = `<p>${'a'.repeat(MOST_DRAFT_BYTES)}</p>`
    let away = true
    const store = storage()
    const copies = storageCopies(() => store)
    const drafts = createDrafts({ backend: { ...backend, save: d => (away && d.html !== BIG ? Promise.reject(new NotSavedYet()) : backend.save(d)) }, copies })
    drafts.change(draft().id, () => draft({ html: '<p>Written while away</p>' }))
    await drafts.flush(draft().id)
    expect(copies.list().map(c => c.html)).toEqual(['<p>Written while away</p>'])
    drafts.change(draft().id, () => draft({ html: BIG }))
    await drafts.flush(draft().id)
    expect(drafts.tooLarge(draft().id)).toBe(true)
    expect(copies.list().map(c => c.html)).toEqual(['<p>Written while away</p>'])
    // The next start, the service back: saved from it.
    away = false
    await createDrafts({ backend, copies }).load()
    expect(mem.kept.get(draft().id)?.html).toBe('<p>Written while away</p>')
    // Closed anyway instead, it goes with the rest of what wasn't saved, as the question says.
    const other = 'd-0000000000000002'
    away = true
    drafts.change(other, () => draft({ id: other, html: '<p>Away</p>' }))
    await drafts.flush(other)
    drafts.change(other, () => draft({ id: other, html: BIG, open: false }))
    await drafts.flush(other)
    expect(copies.list().map(c => c.html)).toEqual(['<p>Away</p>'])
    await drafts.leaveUnsaved(other)
    expect(copies.list()).toEqual([])
  })

  it('one too large is known at once as Mail quits, though an earlier save is still unanswered, and stays so once that is kept (#454)', async () => {
    const { backend } = counting()
    let answer = () => {}
    const slow = new Promise<void>(resolve => (answer = resolve))
    const drafts = createDrafts({ backend: { ...backend, save: d => (d.html.includes('Slow') ? slow.then(() => backend.save(d)) : backend.save(d)) }, copies: storageCopies(() => store) })
    const store = storage()
    const id = draft().id
    drafts.change(id, () => draft({ html: '<p>Slow</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    drafts.change(id, () => draft({ html: 'a'.repeat(MOST_DRAFT_BYTES) }))
    const counts: number[] = []
    drafts.subscribe(() => counts.push(drafts.tooLargeIds.length))
    const flushed = drafts.flushAll()
    expect(drafts.tooLargeIds).toEqual([id])
    answer()
    await expect(flushed).resolves.toEqual([id])
    // Never none in between: the desktop app would ask a second time about what was agreed to.
    expect(counts.slice(counts.indexOf(1))).not.toContain(0)
  })

  it('closed anyway and opened again before the service answers, what is written then is kept, and counted (#454)', async () => {
    for (const waitingFor of ['its save', 'its list']) {
      const { mem, backend } = counting()
      let answer = () => {}
      const slow = new Promise<void>(resolve => (answer = resolve))
      const drafts = createDrafts({
        backend: {
          ...backend,
          save: d => (waitingFor === 'its save' && d.html.includes('Slow') ? slow.then(() => backend.save(d)) : backend.save(d)),
          list: () => (waitingFor === 'its list' ? slow.then(() => backend.list()) : backend.list()),
        },
      })
      const BIG = 'a'.repeat(MOST_DRAFT_BYTES)
      const id = draft().id
      drafts.change(id, () => draft({ html: '<p>Slow</p>' }))
      await vi.advanceTimersByTimeAsync(1000)
      drafts.change(id, () => draft({ html: BIG, open: false }))
      const left = drafts.flush(id).then(() => drafts.leaveUnsaved(id))
      await vi.advanceTimersByTimeAsync(0)
      drafts.opened(id)
      drafts.change(id, () => draft({ html: `${BIG}b` }))
      // Not saved yet as the save answers; on its way as the list does.
      if (waitingFor === 'its list') await vi.advanceTimersByTimeAsync(1000)
      answer()
      await left
      await vi.advanceTimersByTimeAsync(1000)
      expect(drafts.tooLargeIds, waitingFor).toEqual([id])
      expect(drafts.get(id)?.html.endsWith('b'), waitingFor).toBe(true)
      expect(mem.kept.get(id), waitingFor).toMatchObject({ html: '<p>Slow</p>', open: true })
    }
  })

  it('closed anyway as it is written, an earlier save failing with the service away, it is neither listed nor counted (#454)', async () => {
    const { mem, backend } = counting()
    let fail = () => {}
    const away = new Promise<never>((_, reject) => (fail = () => reject(new NotSavedYet())))
    const store = storage()
    const copies = storageCopies(() => store)
    const drafts = createDrafts({ backend: { ...backend, save: d => (d.html.includes('Slow') ? away : backend.save(d)), list: () => Promise.reject(new Error('away')) }, copies })
    const id = draft().id
    const BIG = 'a'.repeat(MOST_DRAFT_BYTES)
    drafts.change(id, () => draft({ html: '<p>Slow</p>' }))
    await vi.advanceTimersByTimeAsync(1000)
    // Written just before the window closes: its own save hasn't been made yet.
    drafts.change(id, () => draft({ html: BIG }))
    await vi.advanceTimersByTimeAsync(500)
    drafts.change(id, () => draft({ html: BIG, open: false }))
    const left = drafts.flush(id).then(() => drafts.leaveUnsaved(id))
    expect(drafts.tooLargeIds).toEqual([id])
    fail()
    await left
    // Nor again later: no try of either is left.
    await vi.advanceTimersByTimeAsync(60_000)
    expect(drafts.tooLargeIds).toEqual([])
    expect(drafts.items).toEqual([])
    expect(drafts.dirty).toBe(false)
    expect(copies.list()).toEqual([])
    expect(mem.kept.size).toBe(0)
  })

  it('a Discard undone stays listed, only this page having it, until it is discarded again', async () => {
    const { backend } = sized()
    const drafts = createDrafts({ backend })
    const id = draft().id
    drafts.change(id, () => draft({ html: '<p>BIG</p>' }))
    await drafts.flush(id)
    await drafts.remove(id)
    drafts.change(id, () => draft({ html: '<p>BIG</p>', open: false }))
    await drafts.flush(id)
    // Drafts, shown, asks the service what it has.
    await drafts.refresh()
    expect(drafts.items.map(d => d.html)).toEqual(['<p>BIG</p>'])
    expect(drafts.tooLargeIds).toEqual([id])
    await drafts.remove(id)
    expect(drafts.items).toEqual([])
    expect(drafts.tooLargeIds).toEqual([])
  })

  it('a copy too large read at start is let go, as one refused is', async () => {
    const { backend } = sized()
    const store = storage()
    const copies = storageCopies(() => store)
    copies.put(copied({ html: '<p>BIG</p>' }))
    const drafts = createDrafts({ backend, copies })
    await drafts.load()
    expect(drafts.items).toEqual([])
    expect(drafts.tooLargeIds).toEqual([])
    expect(copies.list()).toEqual([])
  })
})

describe('drafts: the limit the service keeps (#445)', () => {
  it('is 10 MB, counted as the service counts it: UTF-8 bytes of the save as sent, not JS string length', () => {
    expect(MOST_DRAFT_BYTES).toBe(10 * 1024 * 1024)
    expect(overLimit('a'.repeat(MOST_DRAFT_BYTES))).toBe(false)
    expect(overLimit('a'.repeat(MOST_DRAFT_BYTES + 1))).toBe(true)
    // Two bytes each: under the limit in length, over it in bytes.
    const accents = 'é'.repeat(MOST_DRAFT_BYTES / 2 + 1)
    expect(accents.length).toBeLessThan(MOST_DRAFT_BYTES)
    expect(overLimit(accents)).toBe(true)
    expect(overLimit('é'.repeat(MOST_DRAFT_BYTES / 2))).toBe(false)
  })

  it('the service’s 413 says too large; one over the limit isn’t sent at all', async () => {
    let asked = 0
    const answering = (status: number) => serviceBackend((async () => (asked++, new Response('{}', { status }))) as typeof fetch)
    await expect(answering(413).save(draft())).rejects.toBeInstanceOf(TooLarge)
    expect(asked).toBe(1)
    await expect(answering(200).save(draft({ html: 'é'.repeat(MOST_DRAFT_BYTES / 2) }))).rejects.toBeInstanceOf(TooLarge)
    expect(asked).toBe(1)
  })

  it('the made-up mail keeps none over it either', async () => {
    const mem = memoryBackend()
    await expect(mem.save(draft({ html: 'a'.repeat(MOST_DRAFT_BYTES) }))).rejects.toBeInstanceOf(TooLarge)
    expect(mem.kept.size).toBe(0)
  })
})

describe('drafts: removed for good (#42 tombstones)', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('a Discard names the newest revision given out, so a save of it still on its way (timed out here, kept there) is refused', async () => {
    const mem = memoryBackend()
    const removes: [string, number | undefined][] = []
    const late: Draft[] = []
    const backend: DraftBackend = {
      ...mem,
      // Revision 2 reaches the service after the page gave up on it.
      save: d => (d.rev === 2 ? (late.push(d), Promise.reject(new NotSavedYet('timed out'))) : mem.save(d)),
      remove: async (id, rev) => {
        removes.push([id, rev])
        return mem.remove(id, rev)
      },
    }
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft({ html: '<p>One</p>' }))
    await drafts.flush('d-0000000000000001')
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Two</p>' }))
    await drafts.flush('d-0000000000000001')
    await drafts.remove('d-0000000000000001')
    expect(removes).toEqual([['d-0000000000000001', 2]])
    expect(await mem.save(late[0]!)).toBeNull()
    expect(mem.kept.size).toBe(0)
  })

  it('Undo of a Discard saves a revision above the one the Discard named, so it is kept, though pressed before the Discard reached the service', async () => {
    const mem = memoryBackend()
    let release: () => void = () => {}
    const backend: DraftBackend = { ...mem, save: d => (d.rev === 1 ? new Promise(resolve => (release = () => resolve(mem.save(d)))) : mem.save(d)) }
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft())
    void drafts.flush('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    const removed = drafts.remove('d-0000000000000001')
    drafts.change('d-0000000000000001', () => draft({ open: false }))
    const undone = drafts.flush('d-0000000000000001')
    release()
    await removed
    await undone
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
    expect(drafts.get('d-0000000000000001')).toMatchObject({ rev: 2, open: false })
  })

  it('a copy here of a draft sent or discarded since (409, 410) is dropped at start: not listed, not opened, not kept', async () => {
    const mem = memoryBackend()
    const gone = new Set(['d-0000000000000001', 'e-0000000000000001'])
    const backend: DraftBackend = { ...mem, save: d => (gone.has(d.id) ? Promise.resolve(null) : mem.save(d)) }
    const store = storage()
    storageCopies(() => store).put(copied({ html: '<p>Sent since</p>' }))
    storageCopies(() => store).put(copied({ id: 'e-0000000000000001', html: '<p>Discarded since</p>' }))
    storageCopies(() => store).put(copied({ id: 'f-0000000000000001', html: '<p>Still wanted</p>' }))
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    const opened: string[] = []
    expect(await reopenDrafts(next, route => opened.push(route), { done: false })).toBe(1)
    expect(opened).toEqual(['draft:f-0000000000000001'])
    expect(next.items.map(d => d.id)).toEqual(['f-0000000000000001'])
    expect([...mem.kept.keys()]).toEqual(['f-0000000000000001'])
    expect(store.length).toBe(0)
    expect(next.dirty).toBe(false)
  })

  it('a copy left of a draft discarded since (its removal failing here) is saved at its own revision, so it does not pass for an Undo', async () => {
    const mem = memoryBackend()
    await mem.save(draft({ rev: 3 }))
    await mem.remove('d-0000000000000001', 3)
    const store = storage()
    storageCopies(() => store).put(copied({ rev: 3, html: '<p>Discarded</p>' }))
    const next = createDrafts({ backend: mem, copies: storageCopies(() => store) })
    expect(await next.load()).toEqual([])
    expect(mem.kept.size).toBe(0)
    expect(store.length).toBe(0)
  })

  it('a copy kept here however long (Mail not started for weeks after a quit the service missed) is saved at start, not dropped', async () => {
    const { mem, saves, backend } = counting()
    const store = storage()
    vi.setSystemTime(Date.parse('2026-12-19T09:00:00Z'))
    storageCopies(() => store).put(copied({ html: '<p>From long ago</p>', modifiedAt: Date.parse('2026-10-19T09:00:00Z') }))
    storageCopies(() => store).put(copied({ id: 'f-0000000000000001', html: '<p>Recent</p>', modifiedAt: Date.parse('2026-12-01T09:00:00Z') }))
    const next = createDrafts({ backend, copies: storageCopies(() => store) })
    expect((await next.load()).map(d => d.id).sort()).toEqual(['d-0000000000000001', 'f-0000000000000001'])
    expect(saves.map(d => d.id).sort()).toEqual(['d-0000000000000001', 'f-0000000000000001'])
    expect(mem.kept.get('d-0000000000000001')?.html).toBe('<p>From long ago</p>')
    expect(store.length).toBe(0)
  })

  it('a copy the service cannot answer for at start is still shown, and saved once it can', async () => {
    const { mem, state, backend } = flaky()
    const store = storage()
    storageCopies(() => store).put(copied({ html: '<p>Kept here</p>' }))
    const listing: DraftBackend = { ...backend, list: () => mem.list() }
    const next = createDrafts({ backend: listing, copies: storageCopies(() => store) })
    expect((await next.load()).map(d => d.html)).toEqual(['<p>Kept here</p>'])
    state.away = false
    await vi.advanceTimersByTimeAsync(1000)
    expect(mem.kept.get('d-0000000000000001')?.html).toBe('<p>Kept here</p>')
    expect(store.length).toBe(0)
  })
})

describe('drafts: a save answered with a newer version kept (stale)', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  it('takes on the service\'s revision and saves its own text again above it, once', async () => {
    const { mem, saves, backend } = counting()
    // Another window (or a run whose revisions this page doesn't know) kept revision 5, saying something else.
    await mem.save(draft({ rev: 5, html: '<p>Elsewhere</p>' }))
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Here</p>' }))
    await drafts.flush('d-0000000000000001')
    expect(saves.map(d => [d.rev, d.html])).toEqual([
      [1, '<p>Here</p>'],
      [6, '<p>Here</p>'],
    ])
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 6, html: '<p>Here</p>' })
    expect(drafts.get('d-0000000000000001')).toMatchObject({ rev: 6, html: '<p>Here</p>' })
    expect(drafts.dirty).toBe(false)
  })

  it('saving all while the first is on its way names it: its save above the newer one isn\'t answered', async () => {
    const { mem, backend } = counting()
    await mem.save(draft({ rev: 5, html: '<p>Elsewhere</p>' }))
    const answers: (() => void)[] = []
    const copied = new Map<string, Draft>()
    const copies: LocalCopies = { put: d => void copied.set(d.id, d), remove: id => void copied.delete(id), list: () => [...copied.values()], putRemoval() {}, removeRemoval() {}, removals: () => [] }
    const drafts = createDrafts({ copies, backend: { ...backend, save: d => new Promise(resolve => answers.push(() => resolve(backend.save(d)))) } })
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Here</p>' }))
    void drafts.flush('d-0000000000000001')
    const all = drafts.flushAll()
    await vi.advanceTimersByTimeAsync(0)
    answers[0]!()
    await expect(all).resolves.toEqual(['d-0000000000000001'])
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ html: '<p>Elsewhere</p>' })
    // Kept here meanwhile, as Mail may quit now.
    expect([...copied.values()]).toMatchObject([{ rev: 6, html: '<p>Here</p>' }])
    answers[1]!()
    await expect(drafts.flushAll()).resolves.toEqual([])
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 6, html: '<p>Here</p>' })
    expect(copied.size).toBe(0)
  })

  it('saving all names none whose save was refused for good, nor one discarded and undone on its way', async () => {
    const { mem, backend } = counting()
    const answers: ((refused: boolean) => void)[] = []
    const drafts = createDrafts({ backend: { ...backend, save: d => new Promise(resolve => answers.push(refused => resolve(refused ? null : backend.save(d)))) } })
    drafts.change('d-0000000000000001', () => draft())
    const refused = drafts.flushAll()
    await vi.advanceTimersByTimeAsync(0)
    answers[0]!(true)
    await expect(refused).resolves.toEqual([])

    drafts.change('d-0000000000000001', () => draft())
    void drafts.flush('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(0)
    void drafts.remove('d-0000000000000001')
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Undone</p>' }))
    const undone = drafts.flushAll()
    answers[1]!(false)
    await vi.advanceTimersByTimeAsync(0)
    answers[2]!(false)
    await expect(undone).resolves.toEqual([])
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ html: '<p>Undone</p>' })
  })

  it('saves nothing again when the newer version kept says the same', async () => {
    const { mem, saves, backend } = counting()
    await mem.save(draft({ rev: 5, account: 'Me@Example.com' }))
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft())
    await drafts.flush('d-0000000000000001')
    await vi.advanceTimersByTimeAsync(60_000)
    expect(saves.map(d => d.rev)).toEqual([1])
    expect(drafts.get('d-0000000000000001')?.rev).toBe(5)
    // Its next version goes on from the service's.
    drafts.change('d-0000000000000001', () => draft({ html: '<p>More</p>' }))
    await drafts.flush('d-0000000000000001')
    expect(saves.map(d => d.rev)).toEqual([1, 6])
  })

  it('saves again once per answer: a newer one kept again each time is followed, never looped on', async () => {
    const mem = memoryBackend()
    const saves: number[] = []
    let other = 10
    // Each save is answered by a newer version written elsewhere just before it.
    const backend: DraftBackend = {
      ...mem,
      save: async d => {
        saves.push(d.rev)
        if (saves.length <= 2) await mem.save(draft({ rev: (other += 10), html: `<p>Elsewhere ${other}</p>` }))
        return mem.save(d)
      },
    }
    const drafts = createDrafts({ backend })
    drafts.change('d-0000000000000001', () => draft({ html: '<p>Here</p>' }))
    await drafts.flush('d-0000000000000001')
    expect(saves).toEqual([1, 21, 31])
    expect(mem.kept.get('d-0000000000000001')).toMatchObject({ rev: 31, html: '<p>Here</p>' })
  })

  it('leaves it to a newer change of its own, already waiting, to be saved above the service\'s', async () => {
    const { mem, saves, backend } = counting()
    await mem.save(draft({ rev: 5, html: '<p>Elsewhere</p>' }))
    const drafts = createDrafts({ backend })
    let now = draft({ html: '<p>Here</p>' })
    drafts.change(now.id, () => now)
    const first = drafts.flush(now.id)
    now = { ...now, html: '<p>Here, more</p>' }
    drafts.change(now.id, () => now)
    await first
    await vi.advanceTimersByTimeAsync(1000)
    expect(saves.map(d => [d.rev, d.html])).toEqual([
      [1, '<p>Here</p>'],
      [6, '<p>Here, more</p>'],
    ])
  })
})

describe('drafts: made elsewhere (#43)', () => {
  it('opens one made elsewhere by its message id, and only that route', () => {
    const id = 'gmail:me@example.com:m:web1'
    expect(serverDraftOf(serverDraftRoute(id))).toBe(id)
    expect(serverDraftOf(draftRoute('d1'))).toBeNull()
    expect(serverDraftOf('server-draft:')).toBeNull()
  })

  it('a kept draft and the one made elsewhere it was opened from are one draft, either way round (#260)', () => {
    const web = 'gmail:me@example.com:m:web1'
    const list = [draft({ id: 'd1', server: web }), draft({ id: 'd2', bccFrom: 'gmail:me@example.com:m:web2' }), draft({ id: 'd3', server: null, bccFrom: '', adopt: null }), draft({ id: 'd4', adopt: 'gmail:me@example.com:m:web4' })]
    expect(sameDraftRoutes(serverDraftRoute(web), list)).toEqual([serverDraftRoute(web), draftRoute('d1')])
    expect(sameDraftRoutes(draftRoute('d1'), list)).toEqual([draftRoute('d1'), serverDraftRoute(web)])
    expect(sameDraftRoutes(serverDraftRoute('gmail:me@example.com:m:web2'), list)).toEqual([serverDraftRoute('gmail:me@example.com:m:web2'), draftRoute('d2')])
    expect(sameDraftRoutes(draftRoute('d3'), list)).toEqual([draftRoute('d3')])
    // As the service lists it after a restart: only the one it is still to adopt.
    expect(sameDraftRoutes(draftRoute('d4'), list)).toEqual([draftRoute('d4'), serverDraftRoute('gmail:me@example.com:m:web4')])
    expect(sameDraftRoutes(serverDraftRoute('gmail:me@example.com:m:web4'), list)).toEqual([serverDraftRoute('gmail:me@example.com:m:web4'), draftRoute('d4')])
    expect(sameDraftRoutes(serverDraftRoute('gmail:me@example.com:m:other'), list)).toEqual([serverDraftRoute('gmail:me@example.com:m:other')])
    expect(sameDraftRoutes('new', list)).toEqual(['new'])
  })

  it('tells a match only through the service\'s `adopt` as last read, which is asked again before it is taken (#267)', () => {
    const web = 'gmail:me@example.com:m:web1'
    const list = [draft({ id: 'd1', adopt: web }), draft({ id: 'd2', adopt: web, server: web }), draft({ id: 'd3', adopt: web, bccFrom: web })]
    expect(sameOnlyThroughAdopt(serverDraftRoute(web), draftRoute('d1'), list)).toBe(true)
    expect(sameOnlyThroughAdopt(draftRoute('d1'), serverDraftRoute(web), list)).toBe(true)
    // Named by this page too (`server`, before the service answers) or still to read its Bcc from it: one, as it is.
    expect(sameOnlyThroughAdopt(serverDraftRoute(web), draftRoute('d2'), list)).toBe(false)
    expect(sameOnlyThroughAdopt(serverDraftRoute(web), draftRoute('d3'), list)).toBe(false)
    expect(sameOnlyThroughAdopt(draftRoute('d1'), draftRoute('d1'), list)).toBe(false)
    expect(sameOnlyThroughAdopt(serverDraftRoute(web), draftRoute('d4'), list)).toBe(false)
  })

  it('a kept draft is one with the draft made elsewhere only while the service says it is to adopt it (#260)', async () => {
    const web = 'gmail:me@example.com:m:web1'
    const route = serverDraftRoute(web)
    // As the service answers: never `server`; `adopt` while the one made elsewhere is still to be adopted.
    let adopt: string | null = web
    const kept = new Map<string, Draft>()
    const drafts = createDrafts({
      backend: {
        list: async () => [...kept.values()],
        save: async ({ server: _, ...d }) => {
          kept.set(d.id, { ...d, adopt })
          return kept.get(d.id)!
        },
        remove: async () => {},
      },
    })
    const id = 'd-0000000000000001'
    drafts.change(id, () => draft({ id, server: web }))
    await drafts.flush(id)
    expect(sameDraftRoutes(route, drafts.items)).toEqual([route, draftRoute(id)])
    // The uploader found it couldn't adopt it (its Bcc isn't this one's, say): two drafts, each its own window.
    adopt = null
    kept.set(id, { ...kept.get(id)!, adopt })
    await drafts.refresh()
    expect(sameDraftRoutes(route, drafts.items)).toEqual([route])
    // Nor is one the service wouldn't adopt (not a draft, another account's) taken for it as it is saved again.
    drafts.change(id, () => draft({ id, server: web, subject: 'Again' }))
    await drafts.flush(id)
    expect(sameDraftRoutes(route, drafts.items)).toEqual([route])
    expect(sameDraftRoutes(draftRoute(id), drafts.items)).toEqual([draftRoute(id)])
  })

  it('a kept draft changed keeps the service\'s `adopt` until a save of it is answered: not answered, still one (#267)', async () => {
    const web = 'gmail:me@example.com:m:web1'
    const id = 'd-0000000000000001'
    const route = serverDraftRoute(web)
    let answer: () => void = () => {}
    const drafts = createDrafts({
      backend: {
        list: async () => [draft({ id, rev: 2, adopt: web })],
        save: () => new Promise((_, fail) => (answer = () => fail(new NotSavedYet('away')))),
        remove: async () => {},
      },
    })
    await drafts.load()
    // As Compose reads it, opened from Drafts: no `server`, no `adopt`.
    drafts.change(id, () => draft({ id, subject: 'Again' }))
    const saving = drafts.flush(id)
    expect(sameDraftRoutes(route, drafts.items)).toEqual([route, draftRoute(id)])
    await new Promise(r => setTimeout(r, 0))
    answer()
    await saving
    expect(sameDraftRoutes(route, drafts.items)).toEqual([route, draftRoute(id)])
  })

  it('a list asked for before a save was answered doesn\'t put back the `adopt` that answer changed (#260)', async () => {
    const web = 'gmail:me@example.com:m:web1'
    const id = 'd-0000000000000001'
    let adopt: string | null = web
    const kept = new Map<string, Draft>()
    let listed: (v: Draft[]) => void = () => {}
    const drafts = createDrafts({
      backend: {
        list: () => new Promise<Draft[]>(r => (listed = r)),
        save: async ({ server: _, ...d }) => {
          kept.set(d.id, { ...d, adopt })
          return kept.get(d.id)!
        },
        remove: async () => {},
      },
    })
    drafts.change(id, () => draft({ id, server: web }))
    await drafts.flush(id)
    // The list, as the service had it then: still to adopt.
    const asked = drafts.refresh()
    const stale = [{ ...kept.get(id)! }]
    // Found it couldn't meanwhile, as a save's answer says.
    adopt = null
    drafts.change(id, () => draft({ id, subject: 'Again' }))
    await drafts.flush(id)
    listed(stale)
    await asked
    expect(drafts.get(id)?.adopt).toBeNull()
    expect(sameDraftRoutes(serverDraftRoute(web), drafts.items)).toEqual([serverDraftRoute(web)])
  })

  it('a plain-text body becomes the editor\'s paragraphs, every character escaped', () => {
    expect(textHtml('Hi <b>Tess</b> & co\nSee you')).toBe('<p>Hi &lt;b&gt;Tess&lt;/b&gt; &amp; co</p><p>See you</p>')
    expect(textOf(textHtml('a < b'))).toBe('a < b')
    // Indents and columns, which HTML would run together.
    expect(textHtml('  if x\n\ty  = 1')).toBe('<p>\u00a0 if x</p><p>\u00a0\u00a0\u00a0 y\u00a0 = 1</p>')
  })

  it('a copy kept in storage may name the draft it came from, as text or nothing', () => {
    const d = { id: 'd1', rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: '', bcc: '', subject: 'Hi', html: '', attachments: [], sendId: null, open: true, modifiedAt: 1 }
    expect(isDraft(d)).toBe(true)
    expect(isDraft({ ...d, server: 'gmail:me@example.com:m:web1' })).toBe(true)
    expect(isDraft({ ...d, server: null })).toBe(true)
    expect(isDraft({ ...d, server: 7 })).toBe(false)
    expect([isDraft({ ...d, serverFiles: true }), isDraft({ ...d, serverFiles: 'yes' })]).toEqual([true, false])
    // A listed draft's `adopt`, copied with it into a save (#260): text or nothing, else the service refuses the save.
    expect(isDraft({ ...d, adopt: 'gmail:me@example.com:m:web1' })).toBe(true)
    expect(isDraft({ ...d, adopt: null })).toBe(true)
    expect(isDraft({ ...d, adopt: {} })).toBe(false)
    expect([isDraft({ ...d, fromAddress: 'shop@example.net' }), isDraft({ ...d, fromAddress: null }), isDraft({ ...d, fromAddress: 1 })]).toEqual([true, true, false])
  })
})

describe('drafts: opened from one made elsewhere (#43)', () => {
  const thread = { id: 't1', account: 'gmail:me@example.com', subject: 'From the phone' } as unknown as import('./data').Thread
  const message = { id: 'gmail:me@example.com:m:web1', from: 'me', to: ['tess@example.org', 'sam@example.org'], cc: ['sam@example.org'], at: '', body: 'Hi Tess', html: '<p>Hi Tess</p>', loaded: true } as unknown as import('./data').Message

  it('fills in from it, and names it to adopt', () => {
    expect(draftFromElsewhere(message.id, { thread, message })).toEqual({
      server: message.id, account: 'gmail:me@example.com', to: 'tess@example.org', cc: 'sam@example.org', bcc: '', subject: 'From the phone', html: '<p>Hi Tess</p>', attachments: [],
      route: 'new:gmail:me@example.com', inReplyTo: null, fromAddress: null,
    })
    // From an alias there, it is from it here (#275).
    const header = { from: { email: 'Shop@Example.net' }, to: [], cc: [] }
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, header } })?.fromAddress).toBe('shop@example.net')
  })

  it('keeps the Bcc the made-up mail gives it; real mail has none here, as Compose reads it from the server (#254)', () => {
    const written = { subject: 'Plans', to: 'tess@example.org', cc: '', bcc: 'boss@example.com' }
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, written } })?.bcc).toBe('boss@example.com')
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, written: { ...written, bcc: undefined } } })?.bcc).toBe('')
  })

  it('is a reply, from its own account, when that account holds the message it answers; else a new message', () => {
    const answers = { id: 'gmail:me@example.com:m:1', thread: 'gmail:me@example.com:t:1' }
    const written = { subject: 'Re: Lunch', to: 'tess@example.org', cc: '' }
    const own = { ...thread, account: 'me@example.com' }
    expect(draftFromElsewhere(message.id, { thread: own, message: { ...message, written: { ...written, answers } } })).toMatchObject({
      server: message.id, account: 'me@example.com', route: `reply@me@example.com:${answers.thread}`, inReplyTo: answers.id, to: 'tess@example.org', cc: '', subject: 'Re: Lunch',
    })
    expect(draftFromElsewhere(message.id, { thread: own, message: { ...message, written } })).toMatchObject({ route: 'new:me@example.com', inReplyTo: null })
  })

  it('takes over a reply as Gmail, Apple Mail and an iPhone write one, quoting a plain message; not one that quotes a picture or a table', () => {
    const server = (html: string) => draftFromElsewhere(message.id, { thread, message: { ...message, html } })?.server
    // As HtmlSafety gives each.
    for (const quoting of [
      (q: string) => `<div class="mail-body"><div dir="ltr"><div dir="ltr">Yes.</div><br><div class="gmail_quote gmail_quote_container"><div dir="ltr" class="gmail_attr">On Sat, 19 Dec 2026 at 08:00, Tess &lt;<a href="mailto:tess@example.org" target="_blank" rel="noopener noreferrer">tess@example.org</a>&gt; wrote:<br></div><blockquote class="gmail_quote" style="margin:0px 0px 0px 0.8ex;border-left:1px solid rgb(204,204,204);padding-left:1ex">${q}<br>\n<br>\nTess<br>\n</blockquote></div></div>\n</div>`,
      (q: string) => `<div class="mail-body" style="overflow-wrap: break-word; -webkit-nbsp-mode: space; line-break: after-white-space;">Yes.<br id="lineBreakAtBeginningOfMessage"><div><br><blockquote><div>On 19 Dec 2026, at 8:00 AM, Tess &lt;tess@example.org&gt; wrote:</div><br class="Apple-interchange-newline"><div><div>${q}<br><br>Tess<br></div></div></blockquote></div><br></div>`,
      (q: string) => `<div class="mail-body" dir="auto"><div dir="ltr"></div><div dir="ltr">Yes.</div><div dir="ltr"><br><blockquote>On 19 Dec 2026, at 8:00 AM, Tess &lt;tess@example.org&gt; wrote:<br><br></blockquote></div><blockquote><div dir="ltr"><span>${q}</span><br><span></span><br><span>Tess</span><br></div></blockquote></div>`,
    ]) {
      expect(server(quoting('Saturday?')), quoting('')).toBe(message.id)
      for (const q of ['<img src="/api/attachments/1/content">', '<table><tbody><tr><td>10</td></tr></tbody></table>']) expect(server(quoting(q)), quoting(q)).toBeNull()
    }
  })

  it('opens with its files on it, each to be fetched, and says so to the service (#157)', () => {
    const attachments = [{ id: 'gmail:me@example.com:a:1', name: 'plan.pdf', kind: 'pdf' as const, size: '2 KB', tags: [] }]
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, attachments } })).toMatchObject({ server: message.id, serverFiles: true, attachments: ['received:gmail:me@example.com:a:1'] })
    // Not taken over, for its table: it has them all the same.
    const table = draftFromElsewhere(message.id, { thread, message: { ...message, attachments, html: '<table><tbody><tr><td>1</td></tr></tbody></table>' } })
    expect(table).toMatchObject({ server: null, attachments: ['received:gmail:me@example.com:a:1'] })
    expect(table).not.toHaveProperty('serverFiles')
  })

  it("doesn't adopt one whose body hasn't come: the snippet would replace its text on the server", () => {
    const snippet = { ...message, body: 'Hi Te', html: undefined, loaded: false }
    expect(draftFromElsewhere(message.id, { thread, message: snippet })?.server).toBeNull()
  })

  it("doesn't adopt one with a picture from the web, which Compose can't hold", () => {
    const logo = { ...message, html: '<p>Hi Tess</p><img data-remote-src="https://example.com/logo.png">' }
    expect(draftFromElsewhere(message.id, { thread, message: logo })).toMatchObject({ server: null, html: logo.html })
  })

  it("doesn't adopt one with a table, struck-out or raised text: Compose would make 10|20 and 10⁶ read as 10 20 and 106", () => {
    for (const html of ['<table><tr><td>10</td></tr></table>', '<p>10<sup>6</sup></p>', '<p>H<sub>2</sub>O</p>', '<p><s>No</s> Yes</p>', '<p><del>No</del></p>', '<p><strike>No</strike></p>', '<p><span style="text-decoration: line-through">No</span></p>']) {
      expect(draftFromElsewhere(message.id, { thread, message: { ...message, html } })?.server, html).toBeNull()
    }
  })

  it('adopts only one whose words Compose holds all of, letting styling go: anything else, thought of or not, would be lost from the server’s', () => {
    const server = (html: string) => draftFromElsewhere(message.id, { thread, message: { ...message, html } })?.server
    for (const html of [
      '<div dir="ltr">Hi Tess<br><br></div>',
      '<div class="gmail_quote"><blockquote class="gmail_quote">a &lt; b</blockquote></div>',
      '<p><b>Hi</b> <i>there</i>, <a href="https://example.org/a?b=1&amp;c=2" target="_blank">see</a> or <a href="mailto:sam@example.org">write</a></p>',
      '<ol start="3"><li>One<ul><li>Two</li></ul></li></ol>',
      // Apple Mail's, styled on its outside; a colour, a font, a heading.
      '<div style="overflow-wrap: break-word; -webkit-nbsp-mode: space; line-break: after-white-space;">Hi Tess<div><br></div><div>Alex</div></div>',
      '<span style="color:red">Hi</span>', '<p><small>Hi</small> <u>there</u></p>', '<h1 align="center">Hi</h1><hr><p>Tess</p>', '<font color="red" face="Arial">Hi</font>',
      '<style>p.x { margin: 0cm; vertical-align: baseline }</style><p class="x" style="text-decoration: underline">Hi</p>',
      // Outlook's web mail and desktop app; words a style sheet could hold; words pasted from Google Docs into Gmail.
      '<style style="display:none;"> P {margin-top:0;margin-bottom:0;} </style><div class="elementToProof">Hi</div>',
      '<style>\n<!--\n /* Style Definitions */\n p.MsoNormal {margin:0cm;}\n-->\n</style><div class="WordSection1">\n<p class="MsoNormal">Hi</p></div>',
      '<p>The content: a line-through here, display: none there</p>', '<p><span style="vertical-align:baseline;white-space:pre-wrap">Hi there</span></p>',
      // Gmail ends its HTML with a line end; Outlook's desktop app names the numbers and bullets a list has anyway.
      '<div class="mail-body"><div dir="ltr"><span style="white-space:pre-wrap">Hi there</span></div>\r\n</div>', '<ol start="1" type="1"><li>Hi</li></ol><ul type="disc"><li>Tess</li></ul>',
    ]) expect(server(html), html).toBe(message.id)
    for (const html of [
      '<pre>a  b</pre>', '<center>Hi</center>Tess', '<p style="display: none">Hi</p>', '<p>10<span style="vertical-align:super">6</span></p>', '<div style="white-space: pre-wrap">a  b</div>',
      '<style>.x { text-decoration: line-through }</style><p class="x">No</p>', '<ol style="list-style-type: lower-alpha"><li>Hi</li></ol>', '<ol type="a"><li>Hi</li></ol>', '<style>pre, .x { white-space: pre }</style><p class="x">a\nb</p>', '<p dir="rtl">Hi</p>', '<a href="tel:123">Call</a>', '<p><a href="ftp://example.org/">Get</a></p>', '<new-tag>Hi</new-tag>', '<p>Hi</p><!-- x -->',
    ]) expect(server(html), html).toBeNull()
  })

  it("doesn't adopt one whose list item, or list, starts with a list or a quote: Compose would number and nest it anew", () => {
    const server = (html: string) => draftFromElsewhere(message.id, { thread, message: { ...message, html } })?.server
    for (const html of [
      '<ol><li><ol><li>One</li></ol></li><li>Two</li></ol>', '<ol><ol><li>One</li></ol><li>Two</li></ol>', '<ol>\n<li> <b><ul><li>One</li></ul></b></li><li>Two</li></ol>',
      '<ol><li><blockquote>One</blockquote></li><li>Two</li></ol>', '<ol><li><div><ol><li>One</li></ol></div></li><li>Two</li></ol>',
    ]) expect(server(html), html).toBeNull()
    for (const html of [
      '<ol><li>One<ol><li>In it</li></ol></li><li>Two</li></ol>', '<ol><li>One</li><ol><li>In it</li></ol><li>Two</li></ol>', '<ol><li><p>One</p><blockquote>Said</blockquote></li></ol>',
    ]) expect(server(html), html).toBe(message.id)
  })

  it("doesn't adopt one the service dropped something of as it made it safe to show (data-dropped)", () => {
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, html: '<p data-dropped="">Call <a target="_blank">555</a></p>' } })?.server).toBeNull()
  })

  it("has its own subject, not its conversation's, and none when it has none", () => {
    expect(draftFromElsewhere(message.id, { thread, message: { ...message, written: { subject: 'Fwd: From the phone', to: '', cc: '' } } })?.subject).toBe('Fwd: From the phone')
    expect(draftFromElsewhere(message.id, { thread: { ...thread, subject: '(no subject)' }, message: { ...message, written: { subject: '', to: '', cc: '' } } })?.subject).toBe('')
  })

  it('is nothing for another route', () => {
    expect(draftFromElsewhere(null, { thread, message })).toBeUndefined()
    expect(draftFromElsewhere(message.id, undefined)).toBeUndefined()
  })
})

describe('drafts: one finished on another device (#43)', () => {
  it('leaves the list once the service no longer has it; one open, or with a save still to come, stays', async () => {
    const mem = memoryBackend()
    const ids = ['a-0000000000000001', 'b-0000000000000001', 'c-0000000000000001', 'd-0000000000000001']
    for (const id of ids) mem.kept.set(id, { id, rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: '', cc: '', bcc: '', subject: id, html: '', attachments: [], sendId: null, open: id.startsWith('b'), modifiedAt: 1 })
    const drafts = createDrafts({ backend: mem })
    await drafts.load()
    for (const id of ids.slice(0, 3)) mem.kept.delete(id)
    drafts.change(ids[2]!, () => ({ ...drafts.get(ids[2]!)!, subject: 'Changed' }))
    await drafts.refresh()
    expect(drafts.items.map(d => d.id).sort()).toEqual(ids.slice(1))
    await drafts.remove(ids[2]!)
  })
  it('says one may have been sent from another device once the service does, though it was listed before that, and no more once it doesn’t (#179)', async () => {
    const mem = memoryBackend()
    const id = 'a-0000000000000001'
    mem.kept.set(id, draft({ id, open: false, modifiedAt: 1, maybeSent: false }))
    const drafts = createDrafts({ backend: mem })
    await drafts.load()
    for (const maybeSent of [true, false]) {
      mem.kept.set(id, { ...mem.kept.get(id)!, maybeSent })
      await drafts.refresh()
      expect(drafts.get(id)?.maybeSent).toBe(maybeSent)
    }
  })
  it('asking for the list undoes nothing done while it is asked for: a Discard, its Undo, a save, one opened', async () => {
    const mem = memoryBackend()
    const ids = ['a-0000000000000001', 'b-0000000000000001', 'c-0000000000000001', 'd-0000000000000001']
    for (const id of ids) mem.kept.set(id, draft({ id, open: false, modifiedAt: 1 }))
    let answer = (_: Draft[]) => {}
    let asking = false
    const drafts = createDrafts({ backend: { ...mem, list: () => (asking ? new Promise(r => (answer = r)) : mem.list()) } })
    await drafts.load()
    asking = true
    const asked = drafts.refresh()
    const [discarded, undone, saved, opened] = ids as [string, string, string, string]
    await drafts.remove(discarded)
    await drafts.remove(undone)
    for (const id of [undone, saved]) {
      drafts.change(id, () => draft({ id, open: false, subject: 'Newer' }))
      await drafts.flush(id)
    }
    drafts.opened(opened)
    // The service's list as it was before any of it, holding none but the one discarded.
    answer([draft({ id: discarded, open: false })])
    await asked
    expect(drafts.items.map(d => d.id).sort()).toEqual([undone, saved, opened])
  })
})
