import { beforeEach, describe, expect, it, vi } from 'vitest'
import { THREADS } from './data'
import type { Thread } from './data'
import type { ViewId } from './store'

// The store is one module-wide state: each test starts from a fresh copy.
let store: typeof import('./store')
beforeEach(async () => {
  vi.resetModules()
  store = await import('./store')
})

const get = (id: string) => store.threadById(id)!
const all = (): readonly Thread[] => THREADS.map(t => get(t.id))

describe('photos from the address books', () => {
  it('stay gone once contacts are turned off, though mail asked for before then comes after (#828)', () => {
    const photo = `/api/pictures/${'a'.repeat(64)}`
    const falls = get('t-falls')
    const has = { ...falls, messages: falls.messages.map(m => ({ ...m, photo })) }
    const asked = store.asking()
    store.dropPhotos()
    store.mergeThreads([has], [], asked)
    expect(get('t-falls').messages.some(m => m.photo)).toBe(false)
    // Asked for since: from other address books, still on.
    store.mergeThreads([has])
    expect(get('t-falls').messages.every(m => m.photo === photo)).toBe(true)
  })
})

describe('changes and undo', () => {
  it('moves, and Undo puts it back', () => {
    expect(store.moveTo(['t-falls'], 'trash')).toBe('Move to Trash')
    expect(get('t-falls').mailbox).toBe('trash')
    expect(store.undo()).toBe('Move to Trash')
    expect(get('t-falls').mailbox).toBe('inbox')
    expect(store.undo()).toBeNull()
  })

  it('names each step', () => {
    expect(store.moveTo(['t-falls'], 'archive')).toBe('Archive')
    expect(store.moveTo(['t-falls'], 'inbox')).toBe('Move to Inbox')
    expect(store.setFlagged(['t-falls'], true)).toBe('Flag')
    expect(store.setFlagged(['t-falls'], false)).toBe('Unflag')
    expect(store.setUnread(['t-falls'], true)).toBe('Mark as unread')
    expect(store.setUnread(['t-falls'], false)).toBe('Mark as read')
  })

  it('clears Quiet when a thread leaves the Inbox, and keeps it within', () => {
    store.moveTo(['t-rail'], 'inbox')
    expect(get('t-rail').quiet).toBe('newsletter')
    store.moveTo(['t-rail'], 'trash')
    expect(get('t-rail').quiet).toBeUndefined()
  })

  it('sets flags and unread', () => {
    store.setFlagged(['t-falls', 't-ride'], true)
    expect(get('t-falls').flagged && get('t-ride').flagged).toBe(true)
    store.setUnread(['t-ride'], true)
    expect(get('t-ride').unread).toBe(true)
    store.undo()
    expect(get('t-ride').unread).toBe(false)
  })

  it('undoes a step on several threads, and only those', () => {
    store.setFlagged(['t-falls', 't-ride'], true)
    store.setFlagged(['t-beach'], true)
    store.undo()
    expect(get('t-beach').flagged).toBeFalsy()
    expect(get('t-falls').flagged).toBe(true)
    store.undo()
    expect(get('t-falls').flagged).toBeFalsy()
    expect(get('t-ride').flagged).toBeFalsy()
  })

  it('puts a thread moved out of Quiet back in Quiet on Undo', () => {
    store.moveTo(['t-rail'], 'archive')
    expect(store.threadsIn(all(), 'quiet').map(t => t.id)).not.toContain('t-rail')
    store.undo()
    expect(get('t-rail').quiet).toBe('newsletter')
    expect(store.threadsIn(all(), 'quiet').map(t => t.id)).toContain('t-rail')
  })

  it('undoes a Mark as read of several threads back to each one\'s own read state', () => {
    expect(get('t-banksia').unread).toBe(true)
    expect(get('t-ride').unread).toBe(false)
    store.setUnread(['t-banksia', 't-ride'], false)
    store.undo()
    expect(get('t-banksia').unread).toBe(true)
    expect(get('t-ride').unread).toBe(false)
  })

  it('names a move to any other mailbox', () => {
    expect(store.moveTo(['t-falls'], 'drafts')).toBe('Move to Drafts')
  })

  it('moves Quiet mail back to the Inbox', () => {
    expect(store.backToInbox(['t-rail'])).toBe('Move to Inbox')
    expect(get('t-rail').quiet).toBeUndefined()
    expect(get('t-rail').mailbox).toBe('inbox')
    store.undo()
    expect(get('t-rail').quiet).toBe('newsletter')
  })

  it('keeps the last 50 steps', () => {
    // Step i flags on odd i: t-falls starts unflagged, and step 9 (the last one kept from undo) leaves it flagged.
    expect(get('t-falls').flagged).toBe(false)
    for (let i = 0; i < 60; i++) store.setFlagged(['t-falls'], i % 2 === 1)
    let n = 0
    while (store.undo()) n++
    expect(n).toBe(50)
    // The oldest ten are gone: it ends where step 9 left it, not where it began.
    expect(get('t-falls').flagged).toBe(true)
  })

  it('undoes a move of several threads back to where each one was', () => {
    expect(get('t-old').mailbox).toBe('trash')
    store.moveTo(['t-falls', 't-old'], 'archive')
    expect(store.undo()).toBe('Archive')
    expect(get('t-falls').mailbox).toBe('inbox')
    expect(get('t-old').mailbox).toBe('trash')
  })

  it('takes back the steps last first, naming each', () => {
    store.setFlagged(['t-falls'], true)
    store.moveTo(['t-falls'], 'trash')
    expect(store.undo()).toBe('Move to Trash')
    expect(store.undo()).toBe('Flag')
    expect(get('t-falls')).toEqual(THREADS.find(t => t.id === 't-falls'))
  })

  it('tells subscribers', () => {
    const heard = vi.fn()
    const stop = store.subscribe(heard)
    store.setFlagged(['t-falls'], true)
    stop()
    store.setFlagged(['t-falls'], false)
    expect(heard).toHaveBeenCalledTimes(1)
  })
})

describe('markRead', () => {
  it('marks read without an Undo step', () => {
    store.markRead('t-banksia')
    expect(get('t-banksia').unread).toBe(false)
    expect(store.undo()).toBeNull()
  })

  it('is not undone by undoing a later change', () => {
    store.moveTo(['t-falls'], 'trash')
    store.markRead('t-banksia')
    store.undo()
    expect(get('t-falls').mailbox).toBe('inbox')
    expect(get('t-banksia').unread).toBe(false)
  })

  it('is not undone by undoing an earlier step on the same thread', () => {
    expect(get('t-banksia').flagged).toBe(true)
    store.setFlagged(['t-banksia'], false)
    store.markRead('t-banksia')
    store.undo()
    expect(get('t-banksia').flagged).toBe(true)
    expect(get('t-banksia').unread).toBe(false)
  })

  it('still undoes an explicit Mark as read', () => {
    store.setUnread(['t-banksia'], false)
    store.undo()
    expect(get('t-banksia').unread).toBe(true)
  })

  it('keeps a Mark as unread when a later step on the same thread is undone', () => {
    store.setUnread(['t-ride'], true)
    store.moveTo(['t-ride'], 'archive')
    store.undo()
    expect(get('t-ride').mailbox).toBe('inbox')
    expect(get('t-ride').unread).toBe(true)
    store.undo()
    expect(get('t-ride').unread).toBe(false)
  })

  it('takes a Mark as unread back even after the thread was read since', () => {
    store.setUnread(['t-ride'], true)
    store.markRead('t-ride')
    store.setFlagged(['t-ride'], true)
    store.undo()
    expect(get('t-ride').flagged).toBe(false)
    expect(get('t-ride').unread).toBe(false)
    expect(store.undo()).toBe('Mark as unread')
    expect(get('t-ride').unread).toBe(false)
  })

  it('does nothing for no thread or an unknown one', () => {
    expect(store.threadById(null)).toBeUndefined()
    expect(() => store.markRead('nope')).not.toThrow()
  })

  it('does nothing to a read thread', () => {
    const heard = vi.fn()
    store.subscribe(heard)
    store.markRead('t-ride')
    expect(heard).not.toHaveBeenCalled()
  })
})

describe('threadsIn', () => {
  const views: Record<ViewId, (t: Thread) => boolean> = {
    inbox: t => t.mailbox === 'inbox' && !t.quiet,
    quiet: t => t.mailbox === 'inbox' && Boolean(t.quiet),
    flagged: t => t.flagged && t.mailbox !== 'trash' && t.mailbox !== 'spam',
    media: t => t.mailbox !== 'trash' && t.mailbox !== 'spam' && t.messages.some(m => m.attachments?.length),
    drafts: t => t.mailbox === 'drafts',
    sent: t => t.mailbox === 'sent',
    archive: t => t.mailbox === 'archive',
    trash: t => t.mailbox === 'trash',
    spam: t => t.mailbox === 'spam',
  }
  for (const [view, holds] of Object.entries(views) as [ViewId, (t: Thread) => boolean][]) {
    it(`shows ${view}, newest first`, () => {
      const threads = all()
      const shown = store.threadsIn(threads, view)
      expect(shown.length).toBeGreaterThan(0)
      expect(shown.map(t => t.id).sort()).toEqual(threads.filter(holds).map(t => t.id).sort())
      for (let i = 1; i < shown.length; i++) expect(store.latest(shown[i - 1]!) >= store.latest(shown[i]!)).toBe(true)
    })
  }

  it('leaves the Trash out of Media and Flagged', () => {
    store.setFlagged(['t-falls'], true)
    store.moveTo(['t-falls'], 'trash')
    expect(store.threadsIn(all(), 'media').map(t => t.id)).not.toContain('t-falls')
    expect(store.threadsIn(all(), 'flagged').map(t => t.id)).not.toContain('t-falls')
  })

  it('does not reorder what it is given', () => {
    const threads = all()
    const before = threads.map(t => t.id)
    store.threadsIn(threads, 'inbox')
    expect(threads.map(t => t.id)).toEqual(before)
  })
})

describe('placeOf', () => {
  it('names a place that lists the thread, for every thread', () => {
    const threads = all()
    for (const t of threads) expect(store.threadsIn(threads, store.placeOf(t)).map(x => x.id)).toContain(t.id)
  })

  it('names Quiet for quiet mail in the Inbox, and the mailbox once it leaves', () => {
    const quiet = THREADS.find(t => t.quiet && t.mailbox === 'inbox')!
    expect(store.placeOf(get(quiet.id))).toBe('quiet')
    store.moveTo([quiet.id], 'archive')
    expect(store.placeOf(get(quiet.id))).toBe('archive')
    store.undo()
    store.backToInbox([quiet.id])
    expect(store.placeOf(get(quiet.id))).toBe('inbox')
  })
})

describe('threads from the service', () => {
  const real = (over: Partial<Thread> = {}): Thread => ({
    id: 'g1',
    subject: 'Plans',
    mailbox: 'inbox',
    unread: true,
    flagged: false,
    messages: [{ id: 'gm1', from: 'ada@example.org', to: ['me'], at: '2026-12-15T08:00:00Z', body: 'snippet', loaded: false }],
    ...over,
  })

  it('a thread in its mailbox and in Sent is listed in both', () => {
    store.replaceThreads([real({ also: ['sent'] })])
    expect(store.threadsIn([get('g1')], 'inbox').map(t => t.id)).toEqual(['g1'])
    expect(store.threadsIn([get('g1')], 'sent').map(t => t.id)).toEqual(['g1'])
    expect(store.threadsIn([get('g1')], 'archive')).toEqual([])
    // To the Trash, it leaves Sent too; Undo brings both back.
    store.moveTo(['g1'], 'trash')
    expect(store.threadsIn([get('g1')], 'sent')).toEqual([])
    store.undo()
    expect(store.threadsIn([get('g1')], 'sent').map(t => t.id)).toEqual(['g1'])
  })

  it('merges in new and changed threads, keeping bodies shown and what this window changed', () => {
    store.replaceThreads([real(), real({ id: 'g2', unread: false })])
    store.setBodies('g1', new Map([['gm1', { body: 'The whole body', html: '<p>The whole body</p>', loaded: true }]]))
    store.markRead('g2')
    store.setFlagged(['g2'], true)
    store.mergeThreads(
      [
        real({ subject: 'Plans (2)', unread: false }),
        real({ id: 'g2', unread: true, flagged: false }),
        real({ id: 'g3' }),
      ],
      [],
    )
    expect(get('g1').subject).toBe('Plans (2)')
    expect(get('g1').unread).toBe(false)
    expect(get('g1').messages[0]).toMatchObject({ body: 'The whole body', html: '<p>The whole body</p>', loaded: true })
    // Flagged and read here: the service's copy, which doesn't know yet, doesn't undo that.
    expect(get('g2')).toMatchObject({ flagged: true })
    expect(get('g3').id).toBe('g3')
    store.mergeThreads([], ['g3'])
    expect(store.threadById('g3')).toBeUndefined()
    // Undo after bodies came keeps the bodies.
    store.undo()
    expect(get('g2').flagged).toBe(false)
    store.setBodies('g2', new Map([['gm1', { body: 'Body two', loaded: true }]]))
    store.setFlagged(['g2'], true)
    store.undo()
    expect(get('g2').messages[0]!.body).toBe('Body two')
  })

  it("the version a draft is now is found by its Outlook id, never another draft's (#379)", () => {
    const draft = (id: string) => real({ id: `t-${id}`, mailbox: 'drafts', messages: [{ id, from: 'me', to: ['ada@example.org'], at: '2026-12-15T08:00:00Z', body: '', draft: true }] })
    const outlook = 'microsoft:a~b@example.org:m:'
    store.replaceThreads([draft(`${outlook}AAkB~00000000000000b1`), draft(`${outlook}AAk~00000000000000a2`), draft('gmail:a~b@example.org:m:18c0000000000001')])
    expect(store.draftVersionNow(`${outlook}AAk~00000000000000a1`)).toBe(`${outlook}AAk~00000000000000a2`)
    expect(store.draftVersionNow(`${outlook}AAk~00000000000000a2`)).toBeUndefined()
    expect(store.draftVersionNow(`${outlook}gone~00000000000000a1`)).toBeUndefined()
    // No version of one: another draft of an account with a ~ in its address.
    expect(store.draftVersionNow('gmail:a~b@example.org:m:18c0000000000002')).toBeUndefined()
    expect(store.draftVersionNow(`${outlook}AAk`)).toBeUndefined()
  })
})

describe('saving changes to Gmail', () => {
  type Sent = { ids: readonly string[]; change: import('./store').Change; undo?: true | undefined; step?: string }
  const sink = (answer: (s: Sent) => readonly import('./store').Failed[] = () => []) => {
    const sent: Sent[] = []
    store.setChangeSink(async (ids, change, step) => {
      const s: Sent = { ids, change, undo: step?.undo }
      // Kept, but not compared: ids are made up.
      Object.defineProperty(s, 'step', { value: step?.id, enumerable: false })
      sent.push(s)
      return answer(s)
    })
    return sent
  }
  const settle = () => new Promise(r => setTimeout(r, 0))
  /** The keyring found open: every change waiting for it is told. */
  const opens = () => {
    const waiting: (() => void)[] = []
    store.setKeyringOpens(() => new Promise<void>(done => waiting.push(done)))
    return () => waiting.splice(0).forEach(done => done())
  }

  it('sends what changed, one request for threads changed together, and Undo sends it back', async () => {
    const sent = sink()
    store.moveTo(['t-falls', 't-ride'], 'archive')
    store.setFlagged(['t-falls'], true)
    store.undo()
    await settle()
    expect(sent).toEqual([
      { ids: ['t-falls', 't-ride'], change: { mailbox: 'archive' } },
      { ids: ['t-falls'], change: { flagged: true } },
      { ids: ['t-falls'], change: { flagged: false }, undo: true },
    ])
    // Undo names the step it takes back, and each step has a name of its own.
    expect(sent[2]!.step).toBe(sent[1]!.step)
    expect(sent[0]!.step).not.toBe(sent[1]!.step)
  })

  it('marks read on opening, and sends nothing when nothing changed', async () => {
    const sent = sink()
    const unread = THREADS.find(t => t.unread)!
    store.markRead(unread.id)
    store.markRead(unread.id)
    store.setFlagged([unread.id], get(unread.id).flagged ?? false)
    await settle()
    expect(sent).toEqual([{ ids: [unread.id], change: { unread: false } }])
  })

  it('out of Quiet is Primary in Gmail; Quiet is only sent for mail in the Inbox', async () => {
    const sent = sink()
    const quiet = THREADS.find(t => t.quiet && t.mailbox === 'inbox')!
    store.backToInbox([quiet.id])
    await settle()
    expect(sent).toEqual([{ ids: [quiet.id], change: { quiet: 'none' } }])
    expect(store.diff({ ...quiet, mailbox: 'archive' }, { ...quiet, mailbox: 'archive', quiet: undefined })).toEqual({})
  })

  it('Move to Inbox from the Archive or the Trash takes a Gmail category off too, so it lands in the Inbox, not Quiet (#803)', async () => {
    const quiet = THREADS.find(t => t.quiet && t.mailbox === 'inbox')!
    store.replaceThreads([{ ...quiet, id: 'q-archived', mailbox: 'archive' }, { ...quiet, id: 'q-trashed', mailbox: 'trash' }])
    const sent = sink()
    store.backToInbox(['q-archived'])
    store.backToInbox(['q-trashed'])
    await settle()
    expect(sent).toEqual([
      { ids: ['q-archived'], change: { mailbox: 'inbox', quiet: 'none' } },
      { ids: ['q-trashed'], change: { mailbox: 'inbox', quiet: 'none' } },
    ])
    expect(get('q-archived')).toMatchObject({ mailbox: 'inbox', quiet: undefined })
    // Undo puts it back in the Archive, in its category.
    store.undo()
    store.undo()
    expect(get('q-archived')).toMatchObject({ mailbox: 'archive', quiet: quiet.quiet })
    expect(get('q-trashed')).toMatchObject({ mailbox: 'trash', quiet: quiet.quiet })
  })

  it('Move to Inbox of one archived here takes off the category Gmail kept, though the window had cleared it (#803)', async () => {
    const quiet = THREADS.find(t => t.quiet && t.mailbox === 'inbox')!
    const sent = sink()
    store.moveTo([quiet.id], 'archive')
    expect(get(quiet.id).quiet).toBeUndefined()
    store.backToInbox([quiet.id])
    await settle()
    expect(sent).toEqual([
      { ids: [quiet.id], change: { mailbox: 'archive' } },
      { ids: [quiet.id], change: { mailbox: 'inbox', quiet: 'none' } },
    ])
  })

  it('Move to Inbox of a conversation in several places sends only the threads that can come back in (#803)', async () => {
    const quiet = THREADS.find(t => t.quiet && t.mailbox === 'inbox')!
    store.replaceThreads([
      { ...quiet, id: 'mix-archived', mailbox: 'archive', conversation: 'mix' },
      { ...quiet, id: 'mix-sent', mailbox: 'sent', quiet: undefined, conversation: 'mix' },
      { ...quiet, id: 'mix-drafts', mailbox: 'drafts', quiet: undefined, conversation: 'mix' },
    ])
    const sent = sink()
    store.backToInbox(store.rowThreadsThat(store.asConversations(store.allThreads())[0]!, store.canBackIn))
    await settle()
    expect(sent).toEqual([{ ids: ['mix-archived'], change: { mailbox: 'inbox', quiet: 'none' } }])
    expect(get('mix-sent').mailbox).toBe('sent')
    expect(get('mix-drafts').mailbox).toBe('drafts')
    store.undo()
    await settle()
    expect(sent.slice(1)).toEqual([{ ids: ['mix-archived'], change: { mailbox: 'archive' }, undo: true }])
    expect(get('mix-archived')).toMatchObject({ mailbox: 'archive', quiet: quiet.quiet })
    expect(get('mix-sent').mailbox).toBe('sent')
  })

  it('puts back what Gmail refused, in only what the change touched, and says why', async () => {
    sink(({ ids }) => ids.filter(id => id === 't-falls').map(id => ({ id, error: 'Gmail didn’t make the change (HTTP 400).' })))
    // The place is the failed thread's account's (accounts.ts names it by service).
    const asked: (string | undefined)[] = []
    store.setChangePlace(a => (asked.push(a), 'in Gmail'))
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.setUnread(['t-falls'], true)
    store.moveTo(['t-falls', 't-ride'], 'trash')
    await settle()
    expect(get('t-falls').mailbox).toBe('inbox')
    expect(get('t-ride').mailbox).toBe('trash')
    expect(said[0]).toBe('A conversation couldn’t be changed in Gmail, so it is back as it was: Gmail didn’t make the change (HTTP 400).')
    expect(asked).toEqual([get('t-falls').account])
  })

  it('keeps a change the keyring kept from being made, says nothing, and makes it once that is open', async () => {
    let locked = true
    const sent = sink(({ ids }) => (locked ? ids.map(id => ({ id, error: 'Your keyring is locked. Unlock it, then try again.', waits: true })) : []))
    let open: () => void = () => {}
    store.setKeyringOpens(() => new Promise<void>(done => (open = done)))
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    const unread = THREADS.find(t => t.unread)!
    store.markRead(unread.id)
    await settle()
    expect(get(unread.id).unread).toBe(false)
    expect(said).toEqual([])
    expect(sent).toHaveLength(1)
    locked = false
    open()
    await settle()
    await settle()
    expect(sent).toEqual([{ ids: [unread.id], change: { unread: false } }, { ids: [unread.id], change: { unread: false } }])
    expect(get(unread.id).unread).toBe(false)
  })

  it('makes a kept change before one made after it, so marking it unread again while locked stays unread', async () => {
    let locked = true
    const sent = sink(({ ids }) => (locked ? ids.map(id => ({ id, error: 'Your keyring is locked. Unlock it, then try again.', waits: true })) : []))
    let open: () => void = () => {}
    store.setKeyringOpens(() => new Promise<void>(done => (open = done)))
    const unread = THREADS.find(t => t.unread)!
    store.markRead(unread.id)
    await settle()
    store.setUnread([unread.id], true)
    await settle()
    locked = false
    open()
    for (let i = 0; i < 5; i++) await settle()
    expect(sent.map(s => s.change)).toEqual([{ unread: false }, { unread: false }, { unread: true }])
    expect(get(unread.id).unread).toBe(true)
  })

  it('replays the changes kept for the keyring once, each thread’s in order, showing them made meanwhile', async () => {
    let locked = true
    const sent = sink(({ ids }) => (locked ? ids.map(id => ({ id, error: 'Your keyring is locked. Unlock it, then try again.', waits: true })) : []))
    const open = opens()
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.markRead('t-falls')
    store.moveTo(['t-falls', 't-ride'], 'trash')
    store.setFlagged(['t-ride'], true)
    store.undo()
    store.moveTo(['t-banksia'], 'archive')
    store.undo()
    for (let i = 0; i < 5; i++) await settle()
    // Shown as made, nothing said.
    expect([get('t-falls').unread, get('t-falls').mailbox, get('t-ride').mailbox, get('t-ride').flagged, get('t-banksia').mailbox]).toEqual([false, 'trash', 'trash', false, 'inbox'])
    expect(said).toEqual([])
    const before = sent.length
    locked = false
    open()
    for (let i = 0; i < 10; i++) await settle()
    const replayed = sent.slice(before)
    const of = (id: string) => replayed.filter(s => s.ids.includes(id)).map(s => s.change)
    expect(of('t-falls')).toEqual([{ unread: false }, { mailbox: 'trash' }])
    expect(of('t-ride')).toEqual([{ mailbox: 'trash' }, { flagged: true }, { flagged: false }])
    expect(of('t-banksia')).toEqual([{ mailbox: 'archive' }, { mailbox: 'inbox', quiet: 'none' }])
    // Each once: none of them is asked again.
    for (let i = 0; i < 5; i++) await settle()
    expect(sent.length).toBe(before + replayed.length)
    expect([get('t-falls').unread, get('t-falls').mailbox, get('t-ride').mailbox, get('t-ride').flagged, get('t-banksia').mailbox]).toEqual([false, 'trash', 'trash', false, 'inbox'])
    expect(said).toEqual([])
  })

  it('puts back a kept change that fails once replayed, and says nothing of a conversation gone meanwhile', async () => {
    let locked = true
    sink(({ ids }) =>
      ids.map(id => (locked ? { id, error: 'Your keyring is locked. Unlock it, then try again.', waits: true } : { id, error: id === 't-ride' ? 'That conversation is gone.' : 'The server said no.' })),
    )
    const open = opens()
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.setFlagged(['t-falls'], true)
    store.setFlagged(['t-ride'], true)
    await settle()
    // Gone from the window meanwhile: its account signed out of, say.
    store.mergeThreads([], ['t-ride'])
    locked = false
    open()
    for (let i = 0; i < 5; i++) await settle()
    expect(get('t-falls').flagged).toBe(false)
    expect(said).toEqual(['A conversation couldn’t be changed, so it is back as it was: The server said no.'])
  })

  it('locked again as it replays, a kept change waits for the next unlock, and is made once', async () => {
    let locked = true
    const sent = sink(({ ids }) => (locked ? ids.map(id => ({ id, error: 'Your keyring is locked. Unlock it, then try again.', waits: true })) : []))
    const open = opens()
    store.setFlagged(['t-falls'], true)
    await settle()
    // Unlocked, and locked again before the replay reaches the service.
    open()
    for (let i = 0; i < 5; i++) await settle()
    expect(sent).toHaveLength(2)
    locked = false
    open()
    for (let i = 0; i < 5; i++) await settle()
    open()
    for (let i = 0; i < 5; i++) await settle()
    expect(sent.map(s => s.change)).toEqual([{ flagged: true }, { flagged: true }, { flagged: true }])
    expect(get('t-falls').flagged).toBe(true)
  })

  it('names no place when the failed threads’ accounts are on different services', async () => {
    const zoho = { ...get('t-ride'), account: 'bo@example.org' }
    store.replaceThreads([get('t-falls'), zoho])
    sink(({ ids }) => ids.map(id => ({ id, error: 'no' })))
    store.setChangePlace(a => (a === 'bo@example.org' ? 'in Zoho Mail' : 'in Gmail'))
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.moveTo(['t-falls', 't-ride'], 'trash')
    await settle()
    expect(said[0]).toBe('2 conversations couldn’t be changed, so they are back as they were: no')
  })

  it('sends a thread’s changes in order, each once the one before is answered', async () => {
    const answers: (() => void)[] = []
    const sent: import('./store').Change[] = []
    store.setChangeSink(
      (_, change) =>
        new Promise(r => {
          sent.push(change)
          answers.push(() => r([]))
        }),
    )
    store.setFlagged(['t-falls'], true)
    store.setFlagged(['t-falls'], false)
    store.setFlagged(['t-falls'], true)
    await settle()
    expect(sent).toEqual([{ flagged: true }])
    answers[0]!()
    await settle()
    expect(sent).toEqual([{ flagged: true }, { flagged: false }])
    answers[1]!()
    await settle()
    answers[2]!()
    await settle()
    expect(sent).toEqual([{ flagged: true }, { flagged: false }, { flagged: true }])
  })

  it('puts back only what still shows the failed change: a later change stays', async () => {
    let fail: (() => void) | undefined
    store.setChangeSink((ids, change) =>
      'mailbox' in change && change.mailbox === 'archive'
        ? new Promise(r => (fail = () => r(ids.map(id => ({ id, error: 'no' })))))
        : Promise.resolve([]),
    )
    store.moveTo(['t-falls'], 'archive')
    store.moveTo(['t-falls'], 'trash')
    await settle()
    fail!()
    await settle()
    await settle()
    expect(get('t-falls').mailbox).toBe('trash')
  })

  it('a step that changes nothing in Gmail leaves the thread to what the service sends', async () => {
    sink()
    const t = get('t-falls')
    store.setFlagged([t.id], t.flagged ?? false)
    store.mergeThreads([{ ...t, flagged: !t.flagged }])
    expect(get(t.id).flagged).toBe(!t.flagged)
  })

  // The service never shows sent mail as unread on an IMAP or Outlook account, though its server has it so (#333).
  it('Undo has the service take the step back, though nothing shows it any more', async () => {
    const sent = sink()
    const t = THREADS.find(x => x.mailbox === 'sent' && !x.unread)!
    store.setUnread([t.id], true)
    await settle()
    // Sent mail on an IMAP or Outlook account is never shown unread.
    store.mergeThreads([t])
    store.undo()
    await settle()
    expect(sent).toEqual([
      { ids: [t.id], change: { unread: true } },
      { ids: [t.id], change: {}, undo: true },
    ])
    expect(get(t.id).unread).toBe(false)
  })

  it('Undo puts back only what the step changed: a flag, or mail not read, that came since stays (#336)', async () => {
    const sent = sink()
    store.moveTo(['t-falls'], 'archive')
    await settle()
    store.mergeThreads([{ ...get('t-falls'), flagged: true, unread: true }])
    store.undo()
    await settle()
    expect(get('t-falls')).toMatchObject({ mailbox: 'inbox', flagged: true, unread: true })
    // An Undo's change is only what the window shows: the service goes by the step.
    expect(sent.at(-1)).toEqual({ ids: ['t-falls'], change: { mailbox: 'inbox', quiet: 'none' }, undo: true })
  })

  it('Undo leaves a conversation where it was moved since, or where a reply has brought it', async () => {
    const t = THREADS.find(x => x.mailbox === 'sent')!
    sink()
    for (const [id, to, since] of [['t-falls', 'archive', 'trash'], [t.id, 'trash', 'inbox']] as const) {
      store.moveTo([id], to)
      await settle()
      store.mergeThreads([{ ...get(id), mailbox: since }])
      store.undo()
      await settle()
      expect(get(id).mailbox).toBe(since)
    }
  })

  it('Undo of a step the service has forgotten says so in its own words, and shows it as it is', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    sink(s => (s.undo ? s.ids.map(id => ({ id, error: 'Can’t undo this now: Mail restarted since.', forgotten: true })) : []))
    store.moveTo(['t-falls', 't-ride'], 'archive')
    await settle()
    store.undo()
    expect(get('t-falls').mailbox).toBe('inbox')
    await settle()
    expect([get('t-falls').mailbox, get('t-ride').mailbox]).toEqual(['archive', 'archive'])
    expect(said).toEqual(['Can’t undo this now: Mail restarted since.'])
    off()
  })

  it('Undo that left a message moved on another device says just that, not that nothing was changed, and apart from one not made (#353)', async () => {
    const left = 'A message was moved since, so Undo left it where it is.'
    for (const [failed, words] of [
      [[{ id: 't-falls', error: left, left: true }, { id: 't-ride', error: left, left: true }], [left]],
      [[{ id: 't-falls', error: left, left: true }, { id: 't-ride', error: 'No.' }], [left, 'A conversation couldn’t be changed, so it is back as it was: No.']],
    ] as const) {
      const said: string[] = []
      const off = store.onChangeFailed(m => said.push(m))
      const loaded: string[] = []
      store.setChangeSink((_, __, step) => Promise.resolve(step?.undo ? failed : []), ids => loaded.push(...ids))
      store.moveTo(['t-falls', 't-ride'], 'archive')
      await settle()
      loaded.length = 0
      store.undo()
      await settle()
      expect(said).toEqual(words)
      // Shown as the provider holds them.
      expect(loaded.sort()).toEqual(['t-falls', 't-ride'])
      off()
      store.moveTo(['t-falls', 't-ride'], 'inbox')
      await settle()
    }
  })

  it('Undo names only the threads its step asked the service to change, not one that was so already', async () => {
    const sent = sink()
    store.setFlagged(['t-falls'], true)
    await settle()
    store.setFlagged(['t-falls', 't-ride'], true)
    await settle()
    store.undo()
    await settle()
    expect(sent.slice(1)).toEqual([
      { ids: ['t-ride'], change: { flagged: true } },
      { ids: ['t-ride'], change: { flagged: false }, undo: true },
    ])
    expect([get('t-falls').flagged, get('t-ride').flagged]).toEqual([true, false])
  })

  // On an IMAP account one moved in another app comes back as another conversation.
  it('Undo of a step on a conversation gone since says so, and takes back the rest', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    const asked: string[] = []
    store.setChangeSink(async (ids, _, step) => {
      if (step?.undo) asked.push(...ids)
      return step?.undo ? ids.filter(id => id === 't-falls').map(id => ({ id, error: 'That conversation is gone.', gone: true })) : []
    })
    store.moveTo(['t-falls', 't-ride'], 'archive')
    await settle()
    store.mergeThreads([], ['t-falls'])
    store.undo()
    await settle()
    expect(said).toEqual(['Can’t undo this for a conversation moved or deleted since.'])
    expect([...asked].sort()).toEqual(['t-falls', 't-ride'])
    off()
  })

  // Not junk on the junk of a conversation: in the conversation again, its own row gone, its messages still known to the step.
  it('Undo reaches the service for a conversation gone into another since, and says nothing where it could (#856)', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    const sent = sink()
    store.moveTo(['t-falls'], 'archive')
    await settle()
    store.mergeThreads([], ['t-falls'])
    store.undo()
    await settle()
    expect(said).toEqual([])
    expect(sent.slice(1).map(s => [s.ids, s.undo])).toEqual([[['t-falls'], true]])
    off()
  })

  it('Not junk on a conversation’s junk, and its Undo, move the message between the two, whatever comes late (#856)', async () => {
    const sent = sink()
    const ride = get('t-ride')
    const [m1] = ride.messages
    const win = { ...m1!, id: 'win', messageId: 'win@x', from: 'lookalike', at: '2030-01-01T00:00:00Z' }
    const good: Thread = { ...ride, id: 'g', mailbox: 'inbox', unread: false, messages: [{ ...m1!, id: 'g1' }] }
    const both: Thread = { ...good, unread: true, messages: [...good.messages, win] }
    const junk: Thread = { ...good, id: 'g:s:junk', mailbox: 'spam', unread: true, messages: [win] }
    store.replaceThreads([good, junk])
    const early = store.asking()
    store.backToInbox([junk.id])
    // The service tells of both before it answers the change.
    store.mergeThreads([both], [junk.id])
    await settle()
    // What was asked for before the move doesn't bring the row back.
    store.mergeThreads([good, junk], [], early)
    expect(store.allThreads().map(t => t.id)).toEqual(['g'])
    expect(store.messageHolding('win')!.thread.id).toBe('g')
    const before = store.asking()
    expect(store.undo()).toBe('Not junk')
    store.mergeThreads([good, junk])
    await settle()
    store.mergeThreads([both], [junk.id], before)
    expect(store.messageHolding('win')!.thread).toMatchObject({ id: junk.id, mailbox: 'spam' })
    expect(store.conversationById('g')!.messages.map(m => m.id)).toEqual(['g1'])
    expect(sent.map(s => [s.ids, s.undo])).toEqual([[[junk.id], undefined], [[junk.id], true]])
  })

  // Back to different places, so asked in more than one request.
  it('Undo not made for conversations gone from several places says so once', async () => {
    const said: string[] = []
    store.moveTo(['t-ride'], 'archive')
    await settle()
    const off = store.onChangeFailed(m => said.push(m))
    let asked = 0
    store.setChangeSink(async (ids, _, step) => {
      if (step?.undo) asked++
      return step?.undo ? ids.map(id => ({ id, error: 'That conversation is gone.', gone: true })) : []
    })
    store.moveTo(['t-falls', 't-ride'], 'trash')
    await settle()
    store.mergeThreads([], ['t-falls', 't-ride'])
    store.undo()
    await settle()
    expect(asked).toBe(2)
    expect(said).toEqual(['Can’t undo this for 2 conversations moved or deleted since.'])
    off()
  })

  // Not junk on a conversation's junk puts it in the conversation again, its own row gone (#856): then Undo.
  it('Undo not made for a conversation no longer listed gives the service’s reason, once, unless it is gone (#859)', async () => {
    const offline = { error: 'Mail couldn’t reach Gmail. Try again in a moment.' }
    const restarted = { error: 'Can’t undo this now: Mail restarted since.', forgotten: true }
    const gone = { error: 'That conversation is gone.', gone: true }
    const left = { error: 'A message was moved since, so Undo left it where it is.', left: true }
    for (const [falls, ride, words] of [
      [offline, null, 'Can’t undo this for a conversation no longer listed: Mail couldn’t reach Gmail. Try again in a moment.'],
      [offline, offline, 'Can’t undo this for 2 conversations no longer listed: Mail couldn’t reach Gmail. Try again in a moment.'],
      [gone, offline, 'Can’t undo this for a conversation moved or deleted since. Can’t undo this for a conversation no longer listed: Mail couldn’t reach Gmail. Try again in a moment.'],
      [restarted, restarted, restarted.error],
      [left, null, left.error],
      // The one left was taken back otherwise: not counted with the one that wasn't.
      [left, offline, `Can’t undo this for a conversation no longer listed: ${offline.error} ${left.error}`],
    ] as const) {
      store.replaceThreads(THREADS)
      const said: string[] = []
      const off = store.onChangeFailed(m => said.push(m))
      store.setChangeSink(async (ids, _, step) => (step?.undo ? ids.flatMap(id => { const f = id === 't-falls' ? falls : ride; return f ? [{ id, ...f }] : [] }) : []))
      store.moveTo(['t-falls', 't-ride'], 'archive')
      await settle()
      store.mergeThreads([], ['t-falls', 't-ride'])
      store.undo()
      await settle()
      expect(said).toEqual([words])
      off()
    }
  })

  it('Undo not made for the same reason for a conversation listed and one that isn’t says it once (#859)', async () => {
    for (const why of [
      { error: 'Can’t undo this now: Mail restarted since.', forgotten: true },
      { error: 'A message was moved since, so Undo left it where it is.', left: true },
    ]) {
      store.replaceThreads(THREADS)
      const said: string[] = []
      const off = store.onChangeFailed(m => said.push(m))
      store.setChangeSink(async (ids, _, step) => (step?.undo ? ids.map(id => ({ id, ...why })) : []))
      store.moveTo(['t-falls', 't-ride'], 'archive')
      await settle()
      store.mergeThreads([], ['t-falls'])
      store.undo()
      await settle()
      expect(said).toEqual([why.error])
      off()
    }
  })

  // On an IMAP or Outlook account the step moves the messages still there, and says it failed for the one that isn't.
  it('Undo of a step made in part, as a message was gone, says so when the service has forgotten it (#859)', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    const restarted = 'Can’t undo this now: Mail restarted since.'
    sink(s => s.ids.map(id => (s.undo ? { id, error: restarted, forgotten: true } : { id, error: 'That message isn’t there.', gone: true })))
    store.moveTo(['t-falls'], 'archive')
    await settle()
    store.mergeThreads([{ ...get('t-falls'), mailbox: 'archive' }])
    store.undo()
    await settle()
    expect(said.slice(1)).toEqual([restarted])
    expect(get('t-falls').mailbox).toBe('archive')
    off()
  })

  // The service answers for several threads at once: a sync can take one from the window before that.
  it('Undo that fails on a conversation gone while it was asked says so, unless its account was signed out of', async () => {
    for (const signedOut of [false, true]) {
      const said: string[] = []
      const off = store.onChangeFailed(m => said.push(m))
      let answer: (failed: readonly import('./store').Failed[]) => void = () => {}
      store.setChangeSink((_, __, step) => (step?.undo ? new Promise(done => (answer = done)) : Promise.resolve([])))
      store.moveTo(['t-ride'], 'archive')
      await settle()
      store.undo()
      await settle()
      if (signedOut) store.dropThreadsBefore(store.asking())
      else store.mergeThreads([], ['t-ride'])
      answer([{ id: 't-ride', error: 'That message isn’t there.', gone: true }])
      await settle()
      expect(said).toEqual(signedOut ? [] : ['Can’t undo this for a conversation moved or deleted since.'])
      off()
      store.replaceThreads(THREADS)
    }
  })

  it('Undo of a step that never reached the service says nothing more', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    sink(s => s.ids.map(id => ({ id, error: 'no', ...(s.undo ? { forgotten: true } : {}) })))
    store.moveTo(['t-falls'], 'archive')
    await settle()
    expect(said.length).toBe(1)
    store.undo()
    await settle()
    expect(said.length).toBe(1)
    expect(get('t-falls').mailbox).toBe('inbox')
    // The service restarted as it made one: shown made since, so that Undo can't take it back is said.
    store.moveTo(['t-falls'], 'archive')
    await settle()
    store.mergeThreads([{ ...get('t-falls'), mailbox: 'archive' }])
    store.undo()
    await settle()
    expect(said.slice(2)).toEqual(['no'])
    expect(get('t-falls').mailbox).toBe('archive')
    off()
  })

  it('Undo pressed before its step is said to have failed says nothing more, and leaves it as it was', async () => {
    const said: string[] = []
    const off = store.onChangeFailed(m => said.push(m))
    sink(s => s.ids.map(id => ({ id, error: s.undo ? 'forgotten' : 'too slow', ...(s.undo ? { forgotten: true } : {}) })))
    store.moveTo(['t-falls'], 'archive')
    store.undo()
    await settle()
    await settle()
    expect(said).toEqual([expect.stringContaining('too slow')])
    expect(get('t-falls').mailbox).toBe('inbox')
    off()
  })

  it('Undo of an Archive sends the Inbox back, not a Quiet category Gmail still has', async () => {
    const sent = sink()
    store.moveTo(['t-rail'], 'archive')
    store.undo()
    await settle()
    expect(sent.map(s => s.change)).toEqual([{ mailbox: 'archive' }, { mailbox: 'inbox' }])
    expect(get('t-rail').quiet).toBe('newsletter')
  })

  it('Undo of Move to Trash for mail in Sent or Drafts takes it out of the Trash in Gmail', async () => {
    const sent = sink()
    const ids = THREADS.filter(t => t.mailbox === 'sent' || t.mailbox === 'drafts').map(t => t.id)
    store.moveTo(ids, 'trash')
    store.undo()
    await settle()
    expect(sent.map(s => s.change)).toEqual([{ mailbox: 'trash' }, { mailbox: 'archive' }])
  })

  it('a failed Undo of Move to Trash for mail in Sent or Drafts puts it back in the Trash', async () => {
    sink(({ ids, change }) => (change.mailbox === 'archive' ? ids.map(id => ({ id, error: 'no' })) : []))
    const ids = THREADS.filter(t => t.mailbox === 'sent' || t.mailbox === 'drafts').map(t => t.id)
    store.moveTo(ids, 'trash')
    store.undo()
    await settle()
    await settle()
    expect(ids.map(id => get(id).mailbox)).toEqual(ids.map(() => 'trash'))
  })

  it('a service that can’t be reached puts everything back', async () => {
    store.setChangeSink(async () => {
      throw new Error('down')
    })
    const said: string[] = []
    store.onChangeFailed(m => said.push(m))
    store.moveTo(['t-falls', 't-ride'], 'archive')
    await settle()
    expect([get('t-falls').mailbox, get('t-ride').mailbox]).toEqual(['inbox', 'inbox'])
    // No place known for their account: none is named.
    expect(said[0]).toMatch(/^2 conversations couldn’t be changed, so they are back as they were: Mail couldn’t reach its service\.$/)
  })

  it('loads threads again once their changes are settled, as Gmail may hold them otherwise', async () => {
    const reloaded: (readonly string[])[] = []
    store.setChangeSink(async ids => ids.filter(id => id === 't-falls').map(id => ({ id, error: 'no' })), ids => reloaded.push(ids))
    store.moveTo(['t-falls', 't-ride'], 'archive')
    await settle()
    await settle()
    expect(reloaded).toEqual([['t-falls', 't-ride']])
  })
})

describe('conversations', () => {
  const msg = (id: string, at: string, messageId?: string) => ({ id, from: 'ada', to: ['me'], at, body: id, ...(messageId ? { messageId } : {}) })
  const thread = (id: string, over: Partial<Thread> = {}): Thread => ({
    id, subject: `S ${id}`, mailbox: 'inbox', unread: false, flagged: false, messages: [msg(`${id}-m`, '2026-12-01T00:00:00Z')], ...over,
  })
  // The same message in two accounts, and a reply Gmail split into its own thread in the first.
  const home = thread('h', { account: 'me@home.example', conversation: 'h', messages: [msg('h-1', '2026-12-01T00:00:00Z', 'a@x')] })
  const work = thread('w', { account: 'me@work.example', conversation: 'h', unread: true, messages: [msg('w-1', '2026-12-01T00:00:00Z', 'a@x')] })
  const reply = thread('r', { account: 'me@home.example', conversation: 'h', flagged: true, subject: 'Re: S', messages: [msg('r-1', '2026-12-02T00:00:00Z', 'b@x')] })
  const other = thread('o', { account: 'me@home.example', messages: [msg('o-1', '2026-12-03T00:00:00Z', 'c@x')] })

  it('lists one row for each conversation, newest first, each message once', () => {
    const rows = store.asConversations([home, work, reply, other])
    expect(rows.map(r => r.id)).toEqual(['o', 'h'])
    const row = rows[1]!
    expect(row.members).toEqual(['h', 'w', 'r'])
    expect(row.messages.map(m => m.messageId)).toEqual(['a@x', 'b@x'])
    expect(row.subject).toBe('Re: S')
    expect(row.unread).toBe(true)
    expect(row.flagged).toBe(true)
    // A thread with no conversation of its own is its own row, unchanged.
    expect(rows[0]).toBe(other)
  })

  it('the same threads are the same row, so a list needn’t draw it again; one changed, or one more, is another', () => {
    const [first, second] = [store.asOne([home, work]), store.asOne([home, work])]
    expect(second).toBe(first)
    expect(store.asOne([home])).not.toBe(first)
    const flagged = store.asOne([home, { ...work, flagged: true }])
    expect(flagged).not.toBe(first)
    expect(flagged.flagged).toBe(true)
    expect(store.asOne([home, work])).toBe(first)
  })

  it('a place’s count, made without its list, is that of its rows', () => {
    const threads = [home, work, reply, other, { ...other, id: 'q', quiet: 'newsletter' as const, unread: true }, { ...work, id: 's', mailbox: 'archive' as const, also: ['sent' as const], unread: true }, ...THREADS]
    for (const view of ['inbox', 'quiet', 'flagged', 'media', 'drafts', 'sent', 'archive', 'trash'] as const) {
      const rows = store.asConversations(store.threadsIn(threads, view))
      expect(store.conversationsIn(threads, view)).toBe(rows.length)
      expect(store.conversationsIn(threads, view, true)).toBe(rows.filter(t => t.unread).length)
    }
  })

  it('of one time, in the order the service pages threads: the greatest id first, a conversation where its newest thread is', () => {
    const at = '2026-12-04T00:00:00.000Z'
    const same = (id: string, over: Partial<Thread> = {}) => thread(id, { messages: [msg(`${id}-m`, at, `${id}@y`)], ...over })
    // Its row goes by the id 'c1', its newest thread is 'c5'; 'c9' is of the conversation too, and older.
    const of = [same('c5', { conversation: 'c1' }), thread('c9', { conversation: 'c1' })]
    const here = [same('c3'), ...of, same('c8'), thread('late', { messages: [msg('late-m', '2026-12-04T00:00:00.500Z')] }), same('c4')]
    for (const threads of [here, [...here].reverse()]) {
      expect(store.threadsIn(threads, 'inbox').map(t => t.id)).toEqual(['late', 'c8', 'c5', 'c4', 'c3', 'c9'])
      expect(store.asConversations(threads).map(t => t.id)).toEqual(['late', 'c8', 'c1', 'c4', 'c3'])
    }
  })

  it('in one account, only its own threads join; a lone member keeps the conversation as its row id', () => {
    const rows = store.asConversations([work, other])
    expect(rows.map(r => r.id)).toEqual(['o', 'h'])
    expect(rows[1]!.members).toEqual(['w'])
  })

  it('opens the row as every loaded thread of its conversation, or one account’s only', () => {
    store.replaceThreads([home, work, reply, other])
    expect(store.conversationById('h')!.members).toEqual(['h', 'w', 'r'])
    expect(store.conversationById('w')!.members).toEqual(['h', 'w', 'r'])
    expect(store.conversationById('h', 'me@work.example')!.members).toEqual(['w'])
    expect(store.conversationById('nothing')).toBeUndefined()
  })

  it('an action on a row reaches the threads it stands for, not copies elsewhere, and Undo puts each back', () => {
    store.replaceThreads([home, work, reply, other, thread('t', { account: 'me@work.example', conversation: 'h', mailbox: 'trash', messages: [msg('t-1', '2026-11-30T00:00:00Z', 'z@x')] })])
    const row = store.asConversations(store.threadsIn([home, work, reply, other], 'inbox')).find(r => r.id === 'h')!
    expect([...store.rowThreads(row)].sort()).toEqual(['h', 'r', 'w'])
    store.moveTo(store.rowThreads(row), 'archive')
    expect(get('t').mailbox).toBe('trash')
    expect(['h', 'w', 'r', 'o'].map(id => get(id).mailbox)).toEqual(['archive', 'archive', 'archive', 'inbox'])
    store.undo()
    expect(['h', 'w', 'r'].map(id => get(id).mailbox)).toEqual(['inbox', 'inbox', 'inbox'])
  })

  it('reading a row marks every unread thread of it read', () => {
    store.replaceThreads([home, work, reply, other])
    store.markRead('h')
    expect(get('w').unread).toBe(false)
  })

  it('opens a row by the id it was asked for, so the list and the reader agree on what is selected', () => {
    store.replaceThreads([home, work, reply, other])
    // A search lists threads, not conversations: its hit 'w' reads as the whole conversation, still as 'w'.
    expect(store.conversationById('w')!.id).toBe('w')
  })

  it('reads a row in its own place, though a thread of its conversation is elsewhere', () => {
    // The newest thread of the conversation is in the Trash; the Inbox's row is not.
    const trashed = { ...reply, mailbox: 'trash' as const }
    store.replaceThreads([home, work, trashed, other])
    const row = store.asConversations(store.threadsIn([home, work, trashed, other], 'inbox')).find(r => r.id === 'h')!
    const read = store.readerThread(row, null)!
    expect(read.mailbox).toBe('inbox')
    // It reads as the whole conversation, the reply in the Trash too, but acts on the Inbox's threads only.
    expect(read.messages.map(m => m.messageId)).toEqual(['a@x', 'b@x'])
    expect(read.members).toEqual(['w', 'h'])
  })

  it('keeps a conversation’s junk apart: never shown in it, answered from it or read with it, and a row of its own in Junk (#850)', () => {
    // It says it answers the newest of the conversation, and is newer than all of it.
    const junk = { ...reply, id: 'j', mailbox: 'spam' as const, unread: true, messages: [{ ...reply.messages[0]!, id: 'j1', messageId: 'j@x', from: 'lookalike', at: '2030-01-01T00:00:00Z' }] }
    const more = { ...junk, id: 'k', messages: [{ ...junk.messages[0]!, id: 'k1', messageId: 'k@x', at: '2029-01-01T00:00:00Z' }] }
    const threads = [home, work, reply, other, junk, more]
    store.replaceThreads(threads)
    const shown = (t: Thread | undefined) => t!.messages.map(m => m.id)
    for (const row of store.asConversations([home, work, reply])) expect(shown(store.readerThread(row, null))).not.toContain('j1')
    for (const id of ['h', 'w', 'r']) expect(shown(store.conversationById(id))).not.toContain('j1')
    expect(shown(store.conversationById('h')).length).toBeGreaterThan(1)
    // A list of both (a search's) has a row for each.
    const rows = store.asConversations(threads)
    expect(rows.map(r => r.id).sort()).toEqual(['h', 'k', 'o'])
    const inJunk = rows.find(r => r.id === 'k')!
    expect(inJunk).toMatchObject({ mailbox: 'spam', members: ['j', 'k'] })
    expect(shown(store.readerThread(inJunk, null))).toEqual(['k1', 'j1'])
    expect(store.rowHolding(rows, 'j')).toBe('k')
    // Named by its first thread, not its newest: one arriving there leaves the row being read as it was.
    expect(store.asConversations([more])[0]!.id).toBe('k')
    store.markRead('h')
    expect([get('w').unread, get('j').unread, get('k').unread]).toEqual([false, true, true])
    store.markRead('j')
    expect([get('j').unread, get('k').unread]).toEqual([false, false])
    // All there is left of it in Junk: its id names that.
    store.replaceThreads([junk, more])
    expect(shown(store.conversationById('h'))).toEqual(['k1', 'j1'])
  })

  it('tells a thread in Junk from the conversation it began, which has its id (#850)', () => {
    const began = { ...home, mailbox: 'spam' as const }
    store.replaceThreads([began, work, reply])
    const [inJunk] = store.asConversations([began])
    const [elsewhere] = store.asConversations([work, reply])
    expect([inJunk!.id, elsewhere!.id]).toEqual(['h', 'h'])
    const from = (t: Thread | undefined) => [...store.threadsShowing(t!)].sort()
    expect(from(store.readerThread(inJunk, null))).toEqual(['h'])
    expect(from(store.readerThread(elsewhere, null))).not.toContain('h')
    // Named by the id alone, what isn't junk, unless it is said to be.
    expect(from(store.conversationById('h'))).not.toContain('h')
    expect(from(store.conversationById('h', null, undefined, true))).toEqual(['h'])
    // Read in one place, it isn't in the other.
    const both = [{ ...began, unread: true }, work, reply]
    store.replaceThreads(both)
    store.markRead('h', true)
    expect([get('h').unread, get('w').unread]).toEqual([false, true])
    store.replaceThreads(both)
    store.markRead('h')
    expect([get('h').unread, get('w').unread]).toEqual([true, false])
  })

  it('finds the row holding a thread, or a conversation a row stood for before more threads joined it', () => {
    store.replaceThreads([home, work, reply, other])
    const rows = store.asConversations([home, work, reply, other])
    expect(store.rowHolding(rows, 'w')).toBe('h')
    expect(store.rowHolding(rows, 'o')).toBe('o')
    expect(store.rowHolding(rows, 'nothing')).toBeUndefined()
    // The row was 'x' (a conversation of its own), until its thread joined 'h'.
    const joined = { ...work, id: 'x', conversation: 'h' }
    expect(store.rowHolding(store.asConversations([home, joined]), 'x')).toBe('h')
    // In the work account's mailbox the row was 'h' (home's thread, not listed there), until 'h' joined 'a'.
    const moved = [{ ...home, conversation: 'a' }, { ...work, conversation: 'a' }]
    expect(store.rowHolding(store.asConversations([moved[1]!]), 'h', moved)).toBe('a')
  })

  it('the reader loads the bodies of every thread whose messages it shows, not only the row\'s', () => {
    // The reply is in the Trash: the Inbox's row stands for 'h' and 'w', but shows the reply's message too.
    const trashed = { ...reply, mailbox: 'trash' as const }
    store.replaceThreads([home, work, trashed, other])
    const row = store.asConversations(store.threadsIn([home, work, trashed, other], 'inbox')).find(r => r.id === 'h')!
    const read = store.readerThread(row, null)!
    expect([...store.threadsShowing(read)].sort()).toEqual(['r', 'w'])
    // A search's hit, one thread, reads as its whole conversation.
    expect([...store.threadsShowing(store.readerThread(work, null)!)].sort()).toEqual(['r', 'w'])
  })

  it('counts the threads a list\'s rows stand for, to tell whether every thread of a place is here', () => {
    expect(store.threadCount(store.asConversations([home, work, reply, other]))).toBe(4)
    expect(store.threadCount([other])).toBe(1)
  })

  it('a row read in an unread list stays kept though another thread joining gives it a new id', () => {
    const before = store.asConversations([{ ...work, conversation: undefined }])[0]!
    const kept = new Set(store.rowThreads(before))
    const after = store.asConversations([home, work])[0]!
    expect(after.id).not.toBe(before.id)
    expect(store.rowKept(after, kept)).toBe(true)
    expect(store.rowKept(other, kept)).toBe(false)
  })

  it('a reply goes from the account of the message it answers, whichever thread of the conversation holds it', () => {
    // Ada's message is only in the home account; my later one, from work, makes the work thread the newest.
    const theirs = thread('a', { account: 'me@home.example', messages: [{ ...msg('a-1', '2026-12-01T00:00:00Z', 'p@x'), from: 'ada' }] })
    const mine = thread('b', { account: 'me@work.example', conversation: 'a', messages: [{ ...msg('b-1', '2026-12-02T00:00:00Z', 'q@x'), from: 'me' }] })
    store.replaceThreads([theirs, mine])
    const c = store.conversationById('a')!
    expect(c.account).toBe('me@work.example')
    expect(store.accountHolding('a-1')).toBe('me@home.example')
  })
})

describe('Move to a new conversation', () => {
  it('moves the message into a conversation of its own, and Undo joins it again', async () => {
    const ride = get('t-ride')
    expect(store.canSplit(ride, 'm-ride-2')).toBe(true)
    expect(await store.splitOff('m-ride-2')).toEqual({ label: 'Move to a new conversation' })
    expect(get('t-ride').messages.map(m => m.id)).toEqual(['m-ride-1', 'm-ride-3'])
    const fresh = store.allThreads().find(t => t.messages.some(m => m.id === 'm-ride-2'))!
    expect(fresh.id).not.toBe('t-ride')
    expect(fresh.subject).toBe(ride.subject)
    // Its own row in the list, as the reader shows it.
    expect(store.asConversations(store.threadsIn(store.allThreads(), ride.mailbox)).some(r => r.id === fresh.id)).toBe(true)
    expect(store.conversationById('t-ride')!.messages).toHaveLength(2)
    expect(store.undo()).toBe('Move to a new conversation')
    expect(get('t-ride').messages.map(m => m.id)).toEqual(['m-ride-1', 'm-ride-2', 'm-ride-3'])
    expect(store.threadById(fresh.id)).toBeUndefined()
  })

  it('is not offered for the first message, nor in a conversation of one', () => {
    expect(store.canSplit(get('t-ride'), 'm-ride-1')).toBe(false)
    expect(store.canSplit(get('t-falls'), 'm-falls-1')).toBe(false)
  })

  it('with the Mail service, follows its mark of the first message, not the dates', () => {
    // A reply whose clock ran slow is dated first; the service marks the message that answers nothing.
    const [one, two, three] = get('t-ride').messages
    const skewed: Thread = { ...get('t-ride'), messages: [{ ...two!, at: '2000-01-01T00:00:00Z', first: false }, { ...one!, first: true }, { ...three!, first: false }] }
    store.setSplitter({ split: async () => ({ split: 's1' }), rejoin: async () => null })
    expect(store.canSplit(skewed, one!.id)).toBe(false)
    expect(store.canSplit(skewed, two!.id)).toBe(true)
    // The first not shown (older than those loaded): every one shown can go.
    const later: Thread = { ...get('t-ride'), messages: [{ ...two!, first: false }, { ...three!, first: false }] }
    expect(store.canSplit(later, two!.id)).toBe(true)
  })

  it('with the Mail service, isn\'t offered while the mark is unknown (a list page leaves it out)', () => {
    store.setSplitter({ split: async () => ({ split: 's1' }), rejoin: async () => null })
    expect(store.canSplit(get('t-ride'), 'm-ride-1')).toBe(false)
    expect(store.canSplit(get('t-ride'), 'm-ride-2')).toBe(false)
  })

  it('with the Mail service, asks it, and Undo asks it to join them again', async () => {
    const calls: string[] = []
    store.setSplitter({
      split: async id => (calls.push(`split ${id}`), { split: 's1' }),
      rejoin: async id => (calls.push(`rejoin ${id}`), null),
    })
    expect(await store.splitOff('m-ride-2')).toEqual({ label: 'Move to a new conversation' })
    expect(get('t-ride').messages).toHaveLength(3)
    store.undo()
    expect(calls).toEqual(['split m-ride-2', 'rejoin s1'])
    store.setSplitter({ split: async () => ({ error: 'That message is gone.' }), rejoin: async () => null })
    expect(await store.splitOff('m-ride-3')).toEqual({ error: 'That message is gone.' })
  })
})

describe('Move back to the original conversation', () => {
  it('is offered only on a split-off part the service keeps, and asks it to rejoin; Undo splits it again', async () => {
    const calls: string[] = []
    const part: Thread = { ...get('t-ride'), id: 't-ride:s:m-ride-2', split: 's1', messages: get('t-ride').messages.slice(1, 2) }
    store.mergeThreads([{ ...get('t-ride'), messages: get('t-ride').messages.filter(m => m.id !== 'm-ride-2') }, part])
    // Made-up mail keeps no splits past a reload: nothing to move back.
    expect(store.canMoveBack('m-ride-2')).toBe(false)
    store.setSplitter({
      split: async id => (calls.push(`split ${id}`), { split: id }),
      rejoin: async id => (calls.push(`rejoin ${id}`), null),
    })
    expect(store.canMoveBack('m-ride-2')).toBe(true)
    expect(store.canMoveBack('m-ride-1')).toBe(false)
    expect(await store.moveBack('m-ride-1')).toHaveProperty('error')
    expect(await store.moveBack('m-ride-2')).toEqual({ label: 'Move back to the original conversation' })
    expect(store.undo()).toBe('Move back to the original conversation')
    expect(calls).toEqual(['rejoin s1', 'split s1'])
  })
})
