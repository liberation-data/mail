import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createOutbox, LATE_MS, SLOW_SEND_MS } from './outbox'
import type { KeptMessages } from './outbox'
import { accountLabel, composeWait, filesWords, kindOf, logRef, toAppLog } from './outboxLog'
import type { WaitEnd } from './outboxLog'
import type { Outgoing, SendResult } from './source'

const sendId = 'id-0000000000000001'
const ref = logRef(sendId)
const message = (over: Partial<Outgoing> = {}): Omit<Outgoing, 'retry'> => ({ to: 'tess@example.org', subject: 'Hi', text: 'Hello', html: '<p>Hello</p>', sendId, ...over })

describe('how the log names a message and its account (#664)', () => {
  it('names a message by FNV-1a of its send id, as the service does (SendLogTest)', () => {
    expect(logRef('')).toBe('811c9dc5')
    expect(logRef('a')).toBe('e40c292c')
    expect(logRef('foobar')).toBe('bf9cf968')
  })

  it('says what kind of message it is', () => {
    expect(kindOf({ route: 'new', message: message() })).toBe('new message')
    expect(kindOf({ route: 'reply:t1', message: message() })).toBe('reply')
    expect(kindOf({ route: 'replyAll=m1+:t1', message: message() })).toBe('reply')
    expect(kindOf({ route: 'draft:d1', message: message({ inReplyTo: 'm1' }) })).toBe('reply')
    expect(kindOf({ route: 'forward=m1:t1', message: message() })).toBe('forward')
    expect(kindOf({ route: 'new', message: message({ invite: { message: 'm1', answer: 'accepted' } }) })).toBe('invitation answer')
    expect(kindOf({ route: 'new', message: message({ cancel: { event: 'e1', sequence: 1 } }) })).toBe('cancellation')
    const event = { summary: 'S', date: '2027-01-05' }
    expect(kindOf({ route: 'new', message: message({ event }) })).toBe('invitation')
    expect(kindOf({ route: 'new', message: message({ event, change: { event: 'e1', sequence: 1 } }) })).toBe('invitation change')
  })

  it('names an account by its kind and place, never its address', () => {
    const accounts = [
      { email: 'me@example.com', provider: 'gmail' as const },
      { email: 'Me@Example.org', provider: 'imap' as const },
      { email: 'x@example.net', provider: 'microsoft' as const },
      { email: 'old@example.com' },
    ]
    expect(accountLabel('me@example.org', accounts)).toBe('IMAP account 2')
    expect(accountLabel('me@example.com', accounts)).toBe('Gmail account 1')
    expect(accountLabel('x@example.net', accounts)).toBe('Outlook account 3')
    expect(accountLabel('old@example.com', accounts)).toBe('Gmail account 4')
    expect(accountLabel('nobody@example.com', accounts)).toBe('an account not listed')
    expect(accountLabel('me@example.com', null)).toBe('an account not listed')
    expect(accountLabel(undefined, accounts)).toBe('the default account')
  })

  it('says how many files and how large', () => {
    expect(filesWords(0, 5)).toBe('no files')
    expect(filesWords(1)).toBe('1 file')
    expect(filesWords(1, 500)).toBe('1 file (1 KB)')
    expect(filesWords(2, 2.34 * 1024 * 1024)).toBe('2 files (2.3 MB)')
  })

  it('writes to the desktop app, and to nothing without it, never throwing', () => {
    const g = globalThis as { mailNative?: unknown }
    const lines: string[] = []
    try {
      g.mailNative = { outboxLog: (line: string) => lines.push(line) }
      toAppLog('Outbox 00000000: x')
      g.mailNative = { outboxLog: () => { throw new Error('gone') } }
      expect(() => toAppLog('Outbox 00000000: y')).not.toThrow()
      g.mailNative = undefined
      expect(() => toAppLog('Outbox 00000000: z')).not.toThrow()
    } finally {
      delete g.mailNative
    }
    expect(lines).toEqual(['Outbox 00000000: x'])
  })
})

describe('Send’s wait in Compose, in the log (#664)', () => {
  const made = () => {
    let at = 1_000
    const lines: string[] = []
    const wait = composeWait(() => sendId, () => at, line => lines.push(line))
    return { wait, lines, pass: (ms: number) => void (at += ms) }
  }

  it.each<[string, WaitEnd | 'queued', string | null]>([
    ['called off', 'calledOff', 'Send was called off after 7 s waiting in Compose'],
    ['refused by Compose', 'refused', 'not sent, as Compose says after 7 s waiting in Compose'],
    ['Compose closed', 'closed', 'Compose was closed, nothing sent, after 7 s waiting in Compose'],
    ['the forwarded text not to be had', 'noText', 'not sent: the forwarded text could not be had after 7 s waiting in Compose'],
    ['queued: the Outbox says it, with the time given', 'queued', null],
  ])('ends once, %s', (_, how, said) => {
    const { wait, lines, pass } = made()
    wait.start('the forwarded text')
    pass(7_000)
    expect(wait.end(how)).toBe(7_000)
    expect(lines).toEqual([`Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`, ...(said ? [`Outbox ${ref}: ${said}`] : [])])
    // Ended: no other way out says anything more, and a later Send without waiting gives no time.
    for (const again of ['calledOff', 'refused', 'closed', 'noText', 'queued'] as const) expect(wait.end(again)).toBeUndefined()
    expect(lines).toHaveLength(said ? 2 : 1)
  })

  it('Send without it pressed as it waits goes on with the same wait, counted from the first press', () => {
    const { wait, lines, pass } = made()
    wait.start('the forwarded text')
    pass(3_000)
    wait.start('1 file still being fetched or uploaded')
    pass(4_000)
    expect(wait.end('queued')).toBe(7_000)
    expect(lines).toEqual([`Outbox ${ref}: Send pressed; it waits in Compose for the forwarded text`])
  })

  it('a wait begun again after one ended is counted from then', () => {
    const { wait, lines, pass } = made()
    wait.start('the forwarded text')
    pass(2_000)
    wait.end('noText')
    pass(5_000)
    wait.start('1 file still being fetched or uploaded')
    pass(1_000)
    expect(wait.end('queued')).toBe(1_000)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: Send pressed; it waits in Compose for 1 file still being fetched or uploaded`)
  })
})

describe('the Outbox’s life in the log (#664)', () => {
  beforeEach(() => vi.useFakeTimers())
  afterEach(() => vi.useRealTimers())

  const make = (answers: (SendResult | Promise<SendResult>)[] = [], { hidden = false, offline = false, kept = null as KeptMessages | null } = {}) => {
    const lines: string[] = []
    const page = { hidden, offline }
    const send = vi.fn(async (_m: Outgoing) => answers.shift() ?? { sent: true as const, id: 'gm1' })
    const box = createOutbox({ send, now: () => Date.now(), undoSeconds: 10, kept, log: line => lines.push(line), context: { hidden: () => page.hidden, offline: () => page.offline } })
    return { box, lines, page }
  }
  const item = (over: Partial<Outgoing> = {}, route = 'forward=m1:t1') => ({ message: message(over), route, toShown: 'Tess Calder' })
  const clean = (lines: readonly string[]) => lines.every(l => !/example|Tess|Hi\b|Hello|id-0000/.test(l))

  it('says when a message is queued, starts, and is sent, with how long it waited and how long the send took', async () => {
    const { box, lines } = make()
    box.add(item({ attachments: ['f1', 'f2'] }), { bytes: 3 * 1024 * 1024, waited: 37_000 })
    await vi.advanceTimersByTimeAsync(10_000)
    expect(lines).toEqual([
      `Outbox ${ref}: queued, a forward from the default account with 2 files (3.0 MB), after 37 s waiting in Compose; it waits 10 s for Undo`,
      `Outbox ${ref}: send started (try 1), after 10 s in the Outbox`,
      `Outbox ${ref}: sent after 10 s in the Outbox; the send took 0 ms`,
    ])
    expect(clean(lines)).toBe(true)
    // The still-sending timer went with the send: nothing more is said, and no timer is left.
    expect(vi.getTimerCount()).toBe(0)
    await vi.advanceTimersByTimeAsync(SLOW_SEND_MS)
    expect(lines).toHaveLength(3)
  })

  it('says when the Undo timer ran late, and whether the window was hidden then', async () => {
    const { box, lines, page } = make()
    const at = Date.now()
    box.add(item())
    page.hidden = true
    // The page's timers stood still (asleep, or throttled), while the clock went on.
    vi.setSystemTime(at + 10_000 + LATE_MS + 60_000)
    await vi.advanceTimersByTimeAsync(10_000)
    expect(lines[1]).toBe(`Outbox ${ref}: send started (try 1), after 83 s in the Outbox; its timer ran 73 s late, with the window hidden`)
  })

  it('says when a send is still going after a while, and how long it took in the end', async () => {
    let answer: (r: SendResult) => void = () => {}
    const { box, lines } = make([new Promise<SendResult>(r => (answer = r))])
    box.add(item({}, 'new'))
    await vi.advanceTimersByTimeAsync(10_000 + SLOW_SEND_MS)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: still sending after 30 s`)
    expect(box.items[0]!.state).toEqual({ k: 'sending', since: Date.now() - SLOW_SEND_MS })
    answer({ sent: true, id: 'gm1', already: true })
    await vi.advanceTimersByTimeAsync(0)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: found sent by an earlier try after 40 s in the Outbox; the send took 30 s`)
  })

  it('says why one was not sent, with no network if there was none, and what it waits for; then Send again', async () => {
    const { box, lines, page } = make([{ sent: false, error: 'Mail couldn’t reach Gmail for tess@example.org.', uncertain: false }, { sent: false, error: 'lost', uncertain: true, looked: true }])
    page.offline = true
    box.add(item({}, 'reply:t1'))
    await vi.advanceTimersByTimeAsync(10_000)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: not sent; the send took 0 ms, with no network connection. It waits for Send again or Edit`)
    page.offline = false
    box.retry(sendId)
    await vi.advanceTimersByTimeAsync(0)
    expect(lines.slice(-3)).toEqual([
      `Outbox ${ref}: Send again pressed (try 2)`,
      `Outbox ${ref}: send started (try 2), after 10 s in the Outbox`,
      `Outbox ${ref}: may have been sent, looked for in Sent and not found; the send took 0 ms. It waits for Send again or Edit`,
    ])
    expect(clean(lines)).toBe(true)
  })

  it('says when one waits for the keyring, and when that opens', async () => {
    const { box, lines } = make([{ sent: false, error: 'locked', uncertain: false, locked: 'missing' }])
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: waiting for the keyring (not answering); it goes once the keyring opens`)
    box.release()
    await vi.advanceTimersByTimeAsync(0)
    expect(lines.slice(-3, -1)).toEqual([`Outbox ${ref}: the keyring is open, so it goes now`, `Outbox ${ref}: send started (try 1), after 10 s in the Outbox`])
  })

  it('says when one is taken out, and one back from before Mail stopped', async () => {
    const { box, lines } = make()
    box.add(item({}, 'new'))
    await vi.advanceTimersByTimeAsync(4_000)
    box.takeBack(sendId)
    expect(lines.at(-1)).toBe(`Outbox ${ref}: taken out (Undo, Edit or Remove) after 4 s in the Outbox`)
    const kept: KeptMessages = { put: () => true, remove: () => {}, list: () => [{ ...item({ invite: { message: 'm1', answer: 'accepted' } }), tries: 0 }] }
    const back = make([], { kept })
    back.box.restore()
    expect(back.lines).toEqual([`Outbox ${ref}: back from before Mail stopped, not sent; it waits for Send again or Edit`])
  })

  it('says one back from before Mail stopped may have been sent, when it was going as Mail stopped', () => {
    const kept: KeptMessages = { put: () => true, remove: () => {}, list: () => [{ ...item(), tries: 1, maybe: true }] }
    const back = make([], { kept })
    back.box.restore()
    expect(back.lines).toEqual([`Outbox ${ref}: back from before Mail stopped, may have been sent; it waits for Send again or Edit`])
    expect(back.box.items[0]!.state).toMatchObject({ k: 'failed', uncertain: true })
  })

  it('says "an" before an invitation', () => {
    const { box, lines } = make()
    box.add(item({ invite: { message: 'm1', answer: 'accepted' } }, 'new'))
    expect(lines[0]).toBe(`Outbox ${ref}: queued, an invitation answer from the default account with no files; it waits 10 s for Undo`)
    box.takeBack(sendId)
  })

  it('names the account by its kind and place, and earlier tries', () => {
    const lines: string[] = []
    const accounts = [{ email: 'a@example.com', provider: 'gmail' as const }, { email: 'b@example.org', provider: 'imap' as const }]
    const box = createOutbox({ send: async () => ({ sent: true as const, id: 'gm1' }), undoSeconds: 10, log: line => lines.push(line), accountsNow: () => accounts as never })
    box.add({ ...item({ account: 'b@example.org' }), tries: 2 })
    expect(lines[0]).toBe(`Outbox ${ref}: queued, a forward from IMAP account 2 with no files, tried 2 times before; it waits 10 s for Undo`)
    box.takeBack(sendId)
  })

  it('a log that throws stops nothing', async () => {
    const send = vi.fn(async () => ({ sent: true as const, id: 'gm1' }))
    const box = createOutbox({ send, now: () => Date.now(), undoSeconds: 10, log: () => { throw new Error('no log') } })
    box.add(item())
    await vi.advanceTimersByTimeAsync(10_000)
    expect(send).toHaveBeenCalledTimes(1)
    expect(box.items).toHaveLength(0)
  })
})
