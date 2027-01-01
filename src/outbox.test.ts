import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { accountIdOfMessage, accountOfMessage, createOutbox, needsFrom, originalRoute, reopen, setComposeOpener, storedMessages, takenBack, tellCameBack, watchCameBack } from './outbox'
import { createDrafts, memoryBackend } from './drafts'
import type { Draft } from './drafts'
import type { OutboxEvent } from './outbox'
import type { Outgoing, SendResult } from './source'

const message = (sendId = 'id-0000000000000001') => ({ to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId })
const item = (sendId?: string) => ({ message: message(sendId), route: 'reply:t1', toShown: 'Tess Calder' })

describe('the Outbox', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  const make = (...answers: SendResult[]) => {
    const sent: Outgoing[] = []
    const events: OutboxEvent[] = []
    const send = vi.fn(async (m: Outgoing) => {
      sent.push(m)
      return answers.shift() ?? { sent: true as const, id: 'gm1' }
    })
    const box = createOutbox({ send, now: () => Date.now(), undoSeconds: 10 })
    box.watch(e => events.push(e))
    return { box, sent, events }
  }

  it('holds a message for Undo, then sends it and lets it go', async () => {
    const { box, sent, events } = make()
    box.add(item())
    expect(box.items).toHaveLength(1)
    expect(box.items[0]!.state).toEqual({ k: 'waiting', until: Date.now() + 10_000 })
    await vi.advanceTimersByTimeAsync(9_999)
    expect(sent).toHaveLength(0)
    await vi.advanceTimersByTimeAsync(1)
    expect(sent).toEqual([message()])
    expect(box.items).toHaveLength(0)
    expect(events.map(e => e.kind)).toEqual(['added', 'sent'])
  })

  it('says when a retry only found that an earlier try had sent it', async () => {
    const { box, events } = make({ sent: false, error: 'lost', uncertain: true }, { sent: true, id: 'gm1', already: true })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    box.retry(message().sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(events.map(e => [e.kind, e.already])).toEqual([['added', undefined], ['failed', undefined], ['again', undefined], ['sent', true]])
  })

  it('holds one the keyring kept from going, untried, and sends it once when that is open', async () => {
    const { box, sent, events } = make({ sent: false, error: 'Your keyring is locked. Unlock it, then try again.', uncertain: false, locked: 'locked' })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    expect(box.items[0]).toMatchObject({ tries: 0, state: { k: 'held', keyring: 'locked' } })
    // Nothing goes by itself meanwhile.
    await vi.advanceTimersByTimeAsync(600_000)
    expect(sent).toHaveLength(1)
    box.release()
    box.release()
    await vi.advanceTimersByTimeAsync(0)
    expect(sent).toEqual([message(), message()])
    expect(box.items).toHaveLength(0)
    expect(events.map(e => e.kind)).toEqual(['added', 'held', 'sent'])
  })

  it('holds a message that may have gone, sent anyway, as failed: that press was the person’s answer', async () => {
    const { box, events } = make({ sent: false, error: 'lost', uncertain: true, looked: true }, { sent: false, error: 'locked', uncertain: false, locked: 'locked' })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    await vi.advanceTimersByTimeAsync(2_000)
    box.retry(message().sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(events.map(e => e.kind)).toEqual(['added', 'failed', 'again', 'failed'])
  })

  it('gives a message back on Undo, and never sends it', async () => {
    const { box, sent } = make()
    box.add(item())
    await vi.advanceTimersByTimeAsync(5_000)
    expect(box.takeBack(message().sendId)?.message).toEqual(message())
    await vi.advanceTimersByTimeAsync(20_000)
    expect(sent).toHaveLength(0)
    expect(box.items).toHaveLength(0)
  })

  it("won't give back a message that is going", async () => {
    let answer: (r: SendResult) => void = () => {}
    const box = createOutbox({ send: () => new Promise(r => (answer = r)), undoSeconds: 0 })
    box.add(item())
    await vi.advanceTimersByTimeAsync(0)
    expect(box.items[0]!.state.k).toBe('sending')
    expect(box.takeBack(message().sendId)).toBeUndefined()
    answer({ sent: true, id: 'gm1' })
    await vi.advanceTimersByTimeAsync(0)
    expect(box.items).toHaveLength(0)
  })

  it("keeps a message that wasn't sent, with the reason, and tries it again as a retry", async () => {
    const { box, sent, events } = make({ sent: false, error: "Can't tell yet whether it went.", uncertain: true })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    expect(box.items[0]!.state).toEqual({ k: 'failed', error: "Can't tell yet whether it went.", uncertain: true })
    expect(box.items[0]!.maybe).toBe(true)
    expect(events.map(e => e.kind)).toEqual(['added', 'failed'])
    box.retry(message().sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent).toEqual([message(), { ...message(), retry: true }])
    expect(box.items).toHaveLength(0)
  })

  it('sends one that may have gone and was looked for only when Send again is pressed after that was said', async () => {
    const lost: SendResult = { sent: false, error: 'lost', uncertain: true }
    const looked: SendResult = { sent: false, error: "It isn't in Sent.", uncertain: true, looked: true }
    const { box, sent } = make(lost, looked, looked, lost)
    const id = message().sendId
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    // Only told it can't tell: Send again looks, and sends nothing of its own accord.
    box.retry(id)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent.at(-1)).toEqual({ ...message(), retry: true })
    expect(box.items[0]!.state).toEqual({ k: 'failed', error: "It isn't in Sent.", uncertain: true, looked: true })
    // The rest of a double press, before it can have been read, isn't an answer to it.
    const tries = sent.length
    box.retry(id)
    await vi.advanceTimersByTimeAsync(999)
    expect(sent).toHaveLength(tries)
    // Taken back to Compose and sent from there: it is asked again.
    const back = box.takeBack(id)!
    box.add({ message: back.message, route: back.route, toShown: back.toShown, tries: back.tries })
    await vi.advanceTimersByTimeAsync(10_000)
    expect(sent.at(-1)).toEqual({ ...message(), retry: true })
    // Told so, and pressed: sent all the same. Lost again, the next press only looks.
    await vi.advanceTimersByTimeAsync(1_000)
    box.retry(id)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent.at(-1)).toEqual({ ...message(), retry: true, anyway: true })
    box.retry(id)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent.at(-1)).toEqual({ ...message(), retry: true })
    expect(box.items).toHaveLength(0)
  })

  it('hands on the draft kept of what was changed since the try that went', async () => {
    const draft = { id: 'd2' } as Draft
    const { box, events } = make({ sent: true, id: 's1', already: true, draft })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    expect(events.at(-1)).toMatchObject({ kind: 'sent', already: true, draft })
  })

  it("keeps a message whose send threw as not sent, uncertain, so it isn't stuck going and can be tried again", async () => {
    const send = vi.fn(async () => {
      throw new TypeError('body is null')
    })
    const box = createOutbox({ send, undoSeconds: 0 })
    box.add(item())
    await vi.advanceTimersByTimeAsync(0)
    expect(box.items[0]!.state).toMatchObject({ k: 'failed', uncertain: true })
    expect(box.items[0]!.tries).toBe(1)
  })

  it('gives back a message that failed with its tries, so editing and sending it again is still a retry of it', async () => {
    const { box } = make({ sent: false, error: 'Gmail was slow.', uncertain: false })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    const back = box.takeBack(message().sendId)!
    expect(back.tries).toBe(1)
    expect(back.message.sendId).toBe(message().sendId)
  })

  it('keeps each message apart, and a message once', async () => {
    const { box, sent } = make()
    box.add(item('id-a000000000000001'))
    box.add(item('id-a000000000000001'))
    box.add(item('id-b000000000000002'))
    expect(box.items).toHaveLength(2)
    box.takeBack('id-a000000000000001')
    await vi.advanceTimersByTimeAsync(10_000)
    expect(sent.map(m => m.sendId)).toEqual(['id-b000000000000002'])
  })

  it('says when a message is taken back, so its toast can go', async () => {
    const { box, events } = make()
    box.add(item())
    box.takeBack(message().sendId)
    expect(events.map(e => e.kind)).toEqual(['added', 'taken'])
  })

  it('tells those who listen when it changes', () => {
    const { box } = make()
    const listener = vi.fn()
    const stop = box.subscribe(listener)
    box.add(item())
    expect(listener).toHaveBeenCalled()
    stop()
  })

  it('reopens a message taken back in a Compose window of its own, titled and filled from where it came', async () => {
    const opened: string[] = []
    setComposeOpener(route => opened.push(route))
    const { box } = make()
    box.add(item())
    expect(reopen(message().sendId, box)).toBe(true)
    expect(opened).toEqual([`outbox:${message().sendId}`])
    expect(takenBack.get(message().sendId)?.message).toEqual(message())
    expect(originalRoute(`outbox:${message().sendId}`)).toBe('reply:t1')
    expect(originalRoute('outbox:id-unknown')).toBe('new')
    expect(originalRoute('forward:t2')).toBe('forward:t2')
    takenBack.clear()
  })

  it('a new message taken back keeps the account it started from', () => {
    setComposeOpener(() => {})
    const { box } = make()
    box.add({ ...item(), route: 'new:ada@example.org' })
    expect(reopen(message().sendId, box)).toBe(true)
    expect(originalRoute(`outbox:${message().sendId}`)).toBe('new:ada@example.org')
    takenBack.clear()
  })

  it("doesn't reopen a message that is going", async () => {
    const opened: string[] = []
    setComposeOpener(route => opened.push(route))
    const box = createOutbox({ send: () => new Promise<SendResult>(() => {}), undoSeconds: 0 })
    box.add(item())
    await vi.advanceTimersByTimeAsync(0)
    expect(reopen(message().sendId, box)).toBe(false)
    expect(opened).toEqual([])
    expect(takenBack.size).toBe(0)
  })
})

describe('after a page that died with messages in its Outbox', () => {
  const pressed = { id: 'd-0000000000000001', sendId: 'id-0000000000000001' }
  const written = { id: 'd-0000000000000002', sendId: null }

  it('tells how many are open in Compose again: those whose Send was pressed, no more than waited', async () => {
    const tell = vi.fn()
    const stop = watchCameBack(tell)
    await tellCameBack([pressed, written], async () => 1)
    expect(tell).toHaveBeenLastCalledWith(1)
    // One taken back with Undo Send has a send id too, and wasn't waiting.
    await tellCameBack([pressed, pressed, pressed], async () => 2)
    expect(tell).toHaveBeenLastCalledWith(2)
    stop()
  })

  it('says nothing when they went meanwhile, after a restart, or with no desktop app', async () => {
    const tell = vi.fn()
    const stop = watchCameBack(tell)
    await tellCameBack([written], async () => 1)
    await tellCameBack([pressed], async () => 0)
    await tellCameBack([pressed])
    await tellCameBack([pressed], () => Promise.reject(new Error('gone')))
    expect(tell).not.toHaveBeenCalled()
    stop()
  })

  it('tells the app how many of them are still open, so one discarded, closed or gone is never said again', async () => {
    const drafts = createDrafts({ backend: memoryBackend() })
    const one = (n: number): Draft => ({
      id: `d-000000000000000${n}`, rev: 1, account: null, kind: 'new', route: 'new', threadId: null, inReplyTo: null, to: 'tess@example.org', cc: '', bcc: '',
      subject: 'The walk', html: '', attachments: [], sendId: `s-000000000000000${n}`, open: true, modifiedAt: n,
    })
    const opened = [one(1), one(2)]
    opened.forEach(d => drafts.add(d))
    const still = vi.fn()
    await tellCameBack(opened, async () => 2, still, drafts)
    expect(still.mock.calls).toEqual([[2]])
    await drafts.remove(one(1).id)
    expect(still).toHaveBeenLastCalledWith(1)
    drafts.add({ ...one(2), rev: 2, open: false })
    expect(still.mock.calls).toEqual([[2], [1], [0]])
    // All went while the page was away: nothing is open again, nor to be said at its next death.
    still.mockClear()
    await tellCameBack([], async () => 1, still, drafts)
    expect(still.mock.calls).toEqual([[0]])
  })

  it('told before anything listens, is said once something does', async () => {
    await tellCameBack([pressed], async () => 1)
    const tell = vi.fn()
    watchCameBack(tell)()
    expect(tell).toHaveBeenCalledExactlyOnceWith(1)
    watchCameBack(tell)()
    expect(tell).toHaveBeenCalledOnce()
  })
})

describe('a message that is no draft, kept in case Mail stops (#512)', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  const storage = () => {
    const held = new Map<string, string>()
    return {
      held,
      get length() {
        return held.size
      },
      key: (i: number) => [...held.keys()][i] ?? null,
      getItem: (k: string) => held.get(k) ?? null,
      setItem: (k: string, v: string) => void held.set(k, v),
      removeItem: (k: string) => void held.delete(k),
      clear: () => held.clear(),
    }
  }
  const answer = (sendId = 'answer-000000000001') => ({ message: { to: 'tess@example.org', subject: 'Accepted: Planning', text: '', html: '', sendId, invite: { message: 'm1', answer: 'accepted' as const } }, route: '', toShown: 'Tess Calder', event: 'event-1' })
  type Answer = SendResult | Promise<SendResult>
  /** The page as it starts, on what [disk] holds: its Outbox, what it sent, and what was told. */
  const start = (disk: Storage, ...answers: Answer[]) => {
    const sent: Outgoing[] = []
    const events: OutboxEvent[] = []
    const box = createOutbox({ send: async m => (sent.push(m), answers.shift() ?? { sent: true, id: 'gm1' }), kept: storedMessages(() => disk) })
    box.watch(e => events.push(e))
    box.restore()
    return { box, sent, events }
  }
  const never = new Promise<SendResult>(() => {})

  it('is back as not sent at the next start, goes only when asked, once, and is kept no more', async () => {
    const disk = storage()
    start(disk).box.add(answer())
    vi.clearAllTimers()
    const { box, sent, events } = start(disk)
    expect(events.map(e => [e.kind, e.restored])).toEqual([['failed', 'stopped']])
    expect(box.items[0]).toMatchObject({ ...answer(), tries: 0, state: { k: 'failed', uncertain: false, error: 'Mail stopped before it went. Send again to send it.' } })
    await vi.advanceTimersByTimeAsync(600_000)
    expect(sent).toEqual([])
    box.retry(answer().message.sendId)
    await vi.advanceTimersByTimeAsync(0)
    // No try was made before, so none is looked for.
    expect(sent).toEqual([answer().message])
    expect(disk.held.size).toBe(0)
    expect(start(disk).box.items).toEqual([])
  })

  it('stopped as it was going, may have been sent, and is looked for before it is sent again', async () => {
    const disk = storage()
    start(disk, never).box.add(answer())
    await vi.advanceTimersByTimeAsync(10_000)
    const { box, sent } = start(disk)
    expect(box.items[0]).toMatchObject({ tries: 1, state: { k: 'failed', uncertain: true } })
    box.retry(answer().message.sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent).toEqual([{ ...answer().message, retry: true }])
  })

  it('held for the keyring, or turned down, hasn’t gone', async () => {
    for (const result of [{ sent: false, error: 'locked', uncertain: false, locked: 'locked' }, { sent: false, error: 'no', uncertain: false }] as const) {
      const disk = storage()
      start(disk, result).box.add(answer())
      await vi.advanceTimersByTimeAsync(10_000)
      expect(start(disk).box.items[0]!.state).toMatchObject({ k: 'failed', uncertain: false })
    }
  })

  it('says again what was wrong with one that had failed, but not the offer to send one looked for all the same', async () => {
    const disk = storage()
    start(disk, { sent: false, error: 'This invitation has been changed since.', uncertain: false }).box.add(answer())
    await vi.advanceTimersByTimeAsync(10_000)
    for (let i = 0; i < 2; i++) {
      const { box, events } = start(disk)
      expect(box.items[0]).toMatchObject({ tries: 1, state: { k: 'failed', uncertain: false, error: 'This invitation has been changed since.' } })
      expect(box.items[0]).not.toHaveProperty('why')
      expect(events.at(-1)!.restored).toBe('failed')
    }
    const looked = storage()
    start(looked, { sent: false, error: 'Send again sends it a second time if it did.', uncertain: true, looked: true }).box.add(answer())
    await vi.advanceTimersByTimeAsync(10_000)
    const { box, sent } = start(looked)
    expect(box.items[0]!.state).toEqual({ k: 'failed', uncertain: true, error: "Mail stopped before it could tell. Look in Sent; Send again won't send it twice." })
    box.retry(answer().message.sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(sent).toEqual([{ ...answer().message, retry: true }])
  })

  it('leaves nothing behind when the storage fills up after it was kept, and isn’t called safe', async () => {
    for (const end of ['sent', 'taken'] as const) {
      const disk = storage()
      let full = false
      const { box } = start({ ...disk, key: disk.key, get length() { return disk.length }, setItem: (k: string, v: string) => { if (full) throw new Error('full'); disk.setItem(k, v) } } as Storage)
      const heard: boolean[] = []
      box.subscribe(() => box.items[0] && heard.push(box.isSafe(box.items[0], () => false)))
      box.add(answer())
      full = true
      if (end === 'sent') await vi.advanceTimersByTimeAsync(10_000)
      else box.takeBack(answer().message.sendId)
      expect(heard).toEqual(end === 'sent' ? [true, false] : [true])
      expect(disk.held.size).toBe(0)
    }
  })

  it('an invitation taken back into its window is kept until that closes, or it is sent from there', async () => {
    const { invite: _, ...plain } = answer().message
    const invitation = { ...answer(), message: { ...plain, event: { summary: 'Planning' } as never }, route: 'invite' }
    const { sendId } = plain
    const disk = storage()
    const { box } = start(disk)
    box.add(invitation)
    const taken = box.takeBack(sendId)!
    expect(box.items).toEqual([])
    // Mail stops while its window is open.
    expect(start(disk).box.items[0]).toMatchObject({ route: 'invite', state: { k: 'failed', uncertain: false } })
    // Sent again from the window, which then closes.
    box.add(taken)
    box.letGo(sendId)
    expect(disk.held.size).toBe(1)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(disk.held.size).toBe(0)
    // Closed without sending.
    box.add(invitation)
    box.takeBack(sendId)
    box.letGo(sendId)
    expect(disk.held.size).toBe(0)
  })

  it('is kept no more once it is taken back', () => {
    const disk = storage()
    const { box } = start(disk)
    box.add(answer())
    expect(disk.held.size).toBe(1)
    box.takeBack(answer().message.sendId)
    expect(disk.held.size).toBe(0)
  })

  it('is safe only while it is kept; one with a draft, while there is that draft, and isn’t kept twice', () => {
    const disk = storage()
    const { box } = start(disk)
    const heard: boolean[] = []
    box.subscribe(() => heard.push(box.isSafe(box.items.at(-1)!, () => false)))
    box.add(answer())
    expect(heard).toEqual([true])
    box.add({ ...item('with-draft'), message: { ...message('with-draft'), draft: 'd1' } })
    expect([true, false].map(there => box.isSafe(box.items[1]!, () => there))).toEqual([true, false])
    expect(disk.held.size).toBe(1)
    const full = start({ ...storage(), setItem: () => { throw new Error('full') } } as Storage).box
    full.add(answer())
    expect(full.isSafe(full.items[0]!, () => true)).toBe(false)
  })

  it('leaves out, and lets go of, what it can’t read, and touches nothing else', () => {
    const disk = storage()
    disk.setItem('mail.outbox:x', '{')
    disk.setItem('mail.outbox:y', JSON.stringify({ message: { sendId: 'z' } }))
    disk.setItem('other', '1')
    expect(start(disk).box.items).toEqual([])
    expect([...disk.held.keys()]).toEqual(['other'])
  })

  /*
   * Signing out erases the account's data from disk, not only from Mail's view. Mail stopping between the sign-out's answer
   * and the page dropping its copies leaves them; the next start drops those of an account not signed in, as drafts' are.
   */
  describe('of an account signed out of', () => {
    const ADA = 'ada@example.org'
    const BOB = 'bob@example.org'
    /** Signed out of the Gmail account at [address], the only one there. */
    const out = (address: string) => ({ id: `gmail:${address}`, address, wholeAddress: true })
    const named = (sendId: string, account: string) => ({ ...answer(sendId), message: { ...answer(sendId).message, account } })
    /** An answer to an invitation in [account]: it goes from the account the invitation is in, named by its id. */
    const answering = (sendId: string, account: string) => ({ ...answer(sendId), message: { ...answer(sendId).message, invite: { message: `gmail:${account}:m:1`, answer: 'accepted' as const } } })
    const restart = (disk: Storage, signedIn: readonly string[] | null) => {
      const sent: Outgoing[] = []
      const box = createOutbox({ send: async m => (sent.push(m), { sent: true, id: 'gm1' }), kept: storedMessages(() => disk), accounts: async () => signedIn })
      box.restore()
      return { box, sent }
    }

    it('is dropped at the next start, from the Outbox and the page’s storage; the other account’s stays', async () => {
      const disk = storage()
      const before = start(disk).box
      before.add(named('ada-000000000001', ADA))
      before.add(answering('ada-000000000002', ADA))
      before.add(named('bob-000000000001', 'Bob@example.org'))
      before.add(answering('bob-000000000002', BOB))
      vi.clearAllTimers()
      const { box } = restart(disk, [BOB])
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items.map(i => i.message.sendId).sort()).toEqual(['bob-000000000001', 'bob-000000000002'])
      expect([...disk.held.keys()].sort()).toEqual(['mail.outbox:bob-000000000001', 'mail.outbox:bob-000000000002'])
    })

    /** A new invitation naming [account], or none: the service would send one naming none from whichever account is first. */
    const inviting = (sendId: string, account?: string) => {
      const { invite: _, ...plain } = answer(sendId).message
      return { ...answer(sendId), message: { ...plain, event: { summary: 'Planning' } as never, ...(account ? { account } : {}) }, route: 'invite' }
    }
    /** A cancellation of an event [account] organised, naming no account: the service sends it from the event's own. */
    const cancelling = (sendId: string, account: string) => {
      const { invite: _, ...plain } = answer(sendId).message
      return { ...answer(sendId), message: { ...plain, cancel: { event: `gmail:${account}:o:0123456789abcdef0123456789abcdef`, sequence: 0 } } }
    }

    it('a new invitation that names no account stays, kept, and waits for Edit, never sent from a guessed account', async () => {
      const disk = storage()
      start(disk).box.add(inviting('none-000000000001'))
      vi.clearAllTimers()
      const { box, sent } = restart(disk, [BOB])
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items).toHaveLength(1)
      expect(box.items[0]!.state).toEqual({ k: 'failed', uncertain: false, error: 'Mail can’t tell which account it goes from. Choose Edit to send it from there.' })
      expect(needsFrom(box.items[0]!)).toBe(true)
      expect(disk.held.size).toBe(1)
      box.retry('none-000000000001')
      await vi.advanceTimersByTimeAsync(10_000)
      expect(sent).toEqual([])
      expect(box.items[0]!.state.k).toBe('failed')
    })

    it('one whose account can’t be told otherwise stays, as the service sends it from no account but its own', async () => {
      const disk = storage()
      start(disk).box.add(answer('none-000000000002'))
      vi.clearAllTimers()
      const { box } = restart(disk, [BOB])
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items).toHaveLength(1)
      expect(needsFrom(box.items[0]!)).toBe(false)
      expect(disk.held.size).toBe(1)
    })

    it('names the account a message goes from by its id where the message says it, and by its address only otherwise', () => {
      expect(accountIdOfMessage(cancelling('c', 'Ada@example.org').message)).toBe(`gmail:${ADA}`)
      expect(accountIdOfMessage(answering('a', ADA).message)).toBe(`gmail:${ADA}`)
      expect(accountIdOfMessage(named('n', ADA).message)).toBe(null)
      expect(accountOfMessage(named('n', 'Ada@example.org').message)).toBe(ADA)
    })

    it('a cancellation naming no account is of the account that organised its event, at sign-out and at the next start', async () => {
      expect(accountOfMessage(cancelling('c', 'Ada@example.org').message)).toBe(ADA)
      const disk = storage()
      const before = start(disk).box
      before.add(cancelling('ada-000000000003', ADA))
      before.add(cancelling('bob-000000000003', BOB))
      vi.clearAllTimers()
      const { box } = restart(disk, [BOB])
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items.map(i => i.message.sendId)).toEqual(['bob-000000000003'])
      box.forgetAccount(out(BOB))
      expect(disk.held.size).toBe(0)
    })

    it('is dropped once the service answers, when it didn’t as Mail started', async () => {
      const disk = storage()
      start(disk).box.add(named('ada-000000000001', ADA))
      vi.clearAllTimers()
      const answers: (readonly string[] | null)[] = [null, null, [BOB]]
      const box = createOutbox({ send: async () => ({ sent: true, id: 'gm1' }), kept: storedMessages(() => disk), accounts: async () => (answers.length ? answers.shift()! : [BOB]) })
      box.restore()
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items).toHaveLength(1)
      await vi.advanceTimersByTimeAsync(10_000)
      expect(box.items).toEqual([])
      expect(disk.held.size).toBe(0)
    })

    it('stays while it isn’t known which accounts are signed in, as drafts’ copies do', async () => {
      const disk = storage()
      start(disk).box.add(named('ada-000000000001', ADA))
      vi.clearAllTimers()
      const { box } = restart(disk, null)
      await vi.advanceTimersByTimeAsync(0)
      expect(box.items).toHaveLength(1)
      expect(disk.held.size).toBe(1)
    })

    it('of two accounts of one address, signing out of one keeps what is the other’s, and what names only the address', () => {
      const disk = storage()
      const { box } = start(disk)
      const cancelOf = (sendId: string, account: string) => {
        const c = cancelling(sendId, ADA)
        return { ...c, message: { ...c.message, cancel: { event: `${account}:o:0123456789abcdef0123456789abcdef`, sequence: 0 } } }
      }
      box.add(cancelOf('imap-00000000001', `imap:${ADA}`))
      box.add(cancelOf('msft-00000000001', `microsoft:${ADA}`))
      box.add(named('ada-000000000009', ADA))
      box.forgetAccount({ id: `imap:${ADA}`, address: ADA, wholeAddress: false })
      expect([...disk.held.keys()].sort()).toEqual(['mail.outbox:ada-000000000009', 'mail.outbox:msft-00000000001'])
      box.forgetAccount({ id: `microsoft:${ADA}`, address: ADA, wholeAddress: true })
      expect(disk.held.size).toBe(0)
    })

    it('an answer to one of its invitations goes from the page’s storage as it is signed out of, as a message naming it does', () => {
      const disk = storage()
      const { box } = start(disk)
      box.add(answering('ada-000000000002', ADA))
      box.add(answering('bob-000000000002', BOB))
      box.forgetAccount(out(ADA))
      expect([...disk.held.keys()]).toEqual(['mail.outbox:bob-000000000002'])
    })
  })
})
