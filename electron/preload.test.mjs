// The preload, run without Electron: a stand-in ipcRenderer, window and document.
import { readFileSync } from 'node:fs'
import { runInNewContext } from 'node:vm'
import { describe, expect, it } from 'vitest'

const source = readFileSync(new URL('./preload.cjs', import.meta.url), 'utf8')

function load({ argv = [], answers = {}, invokes = {} } = {}) {
  class Element {
    constructor(textField) { this.textField = textField }
    closest() { return this.textField ? this : null }
  }
  const sent = []
  const invoked = []
  const listeners = {}
  const document = { activeElement: new Element(false) }
  const exposed = {}
  const heard = {}
  const electron = {
    contextBridge: { exposeInMainWorld: (name, api) => (exposed[name] = api) },
    ipcRenderer: { send: (channel, ...args) => sent.push([channel, ...args]), sendSync: (channel, ...args) => (args.length && sent.push([channel, ...args]), channel in answers ? answers[channel](...args) : null), on: (channel, fn) => (heard[channel] = fn), removeListener() {}, invoke: (...args) => (invoked.push(args), args[0] in invokes ? Promise.resolve(invokes[args[0]](...args.slice(1))) : Promise.resolve()) },
  }
  const window = { addEventListener: (type, fn) => (listeners[type] = fn) }
  runInNewContext(source, { require: () => electron, process: { platform: 'darwin', argv }, window, document, Element, setTimeout: fn => fn() })
  const focus = textField => {
    const from = document.activeElement
    document.activeElement = textField === null ? { body: true } : new Element(textField)
    if (from !== document.activeElement) listeners.focusout?.()
    if (textField !== null) listeners.focusin?.()
  }
  return { native: exposed.mailNative, menus: () => sent.filter(([c]) => c === 'mail:menus'), focus, sent, invoked, heard }
}

it('preload: tells the page whether the app is packaged (#845)', () => {
  expect(load().native.packaged).toBe(false)
  expect(load({ argv: ['electron', '--mail-packaged'] }).native.packaged).toBe(true)
})

it('preload: tells the page to record its swipes only when the app says so (MAIL_SWIPE_LOG)', () => {
  expect(load().native.swipeLog).toBe(false)
  expect(load({ argv: ['electron', '--mail-swipe-log'] }).native.swipeLog).toBe(true)
})

describe('preload: the menus and whether focus is in a text field', () => {
  it('sends the menus with where focus is, and again only when that changes', () => {
    const { native, menus, focus } = load()
    native.menus.publish([{ id: 'm' }])
    expect(menus()).toEqual([['mail:menus', [{ id: 'm' }], false]])
    focus(false) // another button: nothing to say
    expect(menus()).toHaveLength(1)
    focus(true) // into search, with menus Desk didn't change
    expect(menus().at(-1)).toEqual(['mail:menus', [{ id: 'm' }], true])
    focus(true)
    expect(menus()).toHaveLength(2)
  })

  it('says when focus drops out of a field to nothing, which has no focusin', () => {
    const { native, menus, focus } = load()
    focus(true)
    native.menus.publish([{ id: 'm' }])
    expect(menus().at(-1)[2]).toBe(true)
    focus(null)
    expect(menus().at(-1)).toEqual(['mail:menus', [{ id: 'm' }], false])
  })

  it('sends nothing before the page has published', () => {
    const { menus, focus } = load()
    focus(true)
    expect(menus()).toEqual([])
  })
})

describe('preload: first run', () => {
  it('tells the app whether it shows, waiting for it to know (#507)', () => {
    const { native, sent } = load()
    native.firstRun(true)
    native.firstRun('no')
    expect(sent).toEqual([['mail:first-run', true], ['mail:first-run', false]])
  })
})

describe('preload: the splash after a failed start', () => {
  it('asks the app to try again, with nothing of the page’s (#56)', () => {
    const { native, sent } = load()
    native.tryAgain('ignored')
    expect(sent).toEqual([['mail:try-again']])
  })
})

describe('preload: the system’s Do Not Disturb', () => {
  it('asks the app, with nothing of the page’s: it can’t say what is run (#87)', () => {
    const { native, invoked } = load()
    native.doNotDisturb('ignored')
    expect(invoked).toEqual([['mail:do-not-disturb']])
  })
})

describe('preload: signing in', () => {
  it('names the account whose contacts are asked for, and none for a sign-in', () => {
    const { native, invoked } = load()
    native.startSignIn()
    native.startSignIn('gmail:ada@example.org')
    native.startSignIn(null, 'bob@example.org')
    expect(invoked).toEqual([['mail:start-sign-in', null, null], ['mail:start-sign-in', 'gmail:ada@example.org', null], ['mail:start-sign-in', null, 'bob@example.org']])
  })

  it('asks for Microsoft’s sign-in on its own channel, naming the account signed in to again', () => {
    const { native, invoked } = load()
    native.startMicrosoftSignIn()
    native.startMicrosoftSignIn('ada@example.org')
    expect(invoked).toEqual([['mail:start-microsoft-sign-in', null], ['mail:start-microsoft-sign-in', 'ada@example.org']])
  })
})

describe('preload: the sign-in dialog’s Open Settings', () => {
  it('tells the page, with nothing of the app’s event, until it stops listening', () => {
    const { native, heard } = load()
    const told = []
    native.onOpenAccounts((...args) => told.push(args))
    heard['mail:open-accounts']({ sender: 'the app' })
    expect(told).toEqual([[undefined]])
  })
})

describe('preload: what leaving would lose', () => {
  it('tells the app how many messages wait, and how many drafts are too large to save', () => {
    const { native, sent } = load()
    native.outbox(4, 1, 1, 2)
    expect(sent).toEqual([['mail:outbox', 4, 1, 1, 2]])
  })
})

describe('preload: messages of a page that died, open again', () => {
  it('tells the app how many still are', () => {
    const { native, sent } = load()
    native.lostStillOpen(1)
    expect(sent).toEqual([['mail:lost-still-open', 1]])
  })
})

describe('preload: saving drafts before closing or quitting', () => {
  it('answers the app once the page has saved, and when saving failed', async () => {
    const { native, sent, heard } = load()
    let saved
    native.onFlushDrafts(() => new Promise(resolve => (saved = resolve)))
    heard['mail:flush-drafts']({}, 4)
    await new Promise(r => setImmediate(r))
    expect(sent.filter(([c]) => c === 'mail:drafts-flushed')).toEqual([])
    saved({ unsaved: [], saved: 2 })
    await new Promise(r => setImmediate(r))
    expect(sent.filter(([c]) => c === 'mail:drafts-flushed')).toEqual([['mail:drafts-flushed', 4, [], 2]])

    // The service away: the ids of the drafts it didn't take, for the app's log.
    native.onFlushDrafts(() => Promise.resolve({ unsaved: ['d-0000000000000001', 7], saved: 1 }))
    heard['mail:flush-drafts']({}, 6)
    await new Promise(r => setImmediate(r))
    expect(sent.filter(([c]) => c === 'mail:drafts-flushed').at(-1)).toEqual(['mail:drafts-flushed', 6, ['d-0000000000000001'], 1])

    // Saving failed: no count, so the app logs nothing as saved.
    native.onFlushDrafts(() => Promise.reject(new Error('service away')))
    heard['mail:flush-drafts']({}, 5)
    await new Promise(r => setImmediate(r))
    expect(sent.filter(([c]) => c === 'mail:drafts-flushed').at(-1)).toEqual(['mail:drafts-flushed', 5, [], null])

    native.onFlushDrafts(() => Promise.resolve({ unsaved: 'd-0000000000000001', saved: '2' }))
    heard['mail:flush-drafts']({}, 7)
    await new Promise(r => setImmediate(r))
    expect(sent.filter(([c]) => c === 'mail:drafts-flushed').at(-1)).toEqual(['mail:drafts-flushed', 7, [], null])
  })

  it('hands the app the Outbox’s log lines, as text (#664)', () => {
    const { native, sent } = load()
    native.outboxLog('Outbox 0a1b2c3d: sent')
    native.outboxLog(7)
    expect(sent.slice(-2)).toEqual([['mail:outbox-log', 'Outbox 0a1b2c3d: sent'], ['mail:outbox-log', '7']])
  })

  it('tells the app how slow the window was, in numbers (#665)', () => {
    const { native, sent } = load()
    native.slowWindow('click', 610, 150, 60)
    expect(sent.at(-1)).toEqual(['mail:slow-window', 'click', 610, 150, 60])
  })

  it('tells the app how many Compose windows are open', () => {
    const { native, sent } = load()
    native.composeWindows(2)
    expect(sent.at(-1)).toEqual(['mail:compose-windows', 2])
  })
})

describe('preload: after a page that died', () => {
  it('asks the app how many messages waited in its Outbox', () => {
    const { native, invoked } = load()
    native.lostOutbox()
    expect(invoked).toEqual([['mail:lost-outbox']])
  })
})

it('the preload says which account was signed out of, so the app deletes its copies and drops its cache and that account’s opened files', () => {
  const { native, sent } = load()
  native.signedOut('imap:Ada@Example.org', ['imap:Ada@Example.org', 'Ada@Example.org', 7])
  native.signedOut('imap:ada@example.org', 'nothing')
  // The id as the service has it, for the opened files and the cache's note; the copies' accounts lowercased.
  expect(sent).toEqual([['mail:signed-out', 'imap:Ada@Example.org', ['imap:ada@example.org', 'ada@example.org'], null], ['mail:signed-out', 'imap:ada@example.org', [], null]])
})

describe('preload, the page’s copies in the app’s files (#814)', () => {
  const kept = [{ kind: 'draft', id: 'd-1', value: '{"subject":"Plans"}' }, { kind: 'outbox', id: 'send-1', value: '{}' }, { kind: 'cookie', id: 'x', value: '{}' }]

  it('reads them from the app once, at the first use, and lists each kind’s', () => {
    let asked = 0
    const { native } = load({ answers: { 'mail:page-copies': () => (asked++, kept) } })
    expect(asked).toBe(0)
    expect(native.pageCopies.list('draft')).toEqual([{ id: 'd-1', value: '{"subject":"Plans"}' }])
    expect(native.pageCopies.list('outbox')).toEqual([{ id: 'send-1', value: '{}' }])
    expect(native.pageCopies.list('cookie')).toEqual([])
    expect(asked).toBe(1)
  })

  it('changes them at once for the page, and tells the app each change in order', () => {
    const { native, sent, invoked } = load({ answers: { 'mail:page-copies': () => kept } })
    native.pageCopies.put('draft', 'd-2', 'Ada@Example.org', '{"rev":2}')
    native.pageCopies.remove('draft', 'd-1')
    expect(native.pageCopies.list('draft')).toEqual([{ id: 'd-2', value: '{"rev":2}' }])
    // A put is answered (below); Electron keeps a send and an invoke in the order they are made.
    expect(invoked).toEqual([['mail:page-copy-put', 'draft', 'd-2', 'ada@example.org', '{"rev":2}']])
    expect(sent).toEqual([['mail:page-copy-remove', 'draft', 'd-1']])
  })

  it('tells the page of a copy the app couldn’t write, unless a newer one of it was put or it was removed since', async () => {
    const answers = []
    const { native } = load({ answers: { 'mail:page-copies': () => [] }, invokes: { 'mail:page-copy-put': () => new Promise(done => answers.push(done)) } })
    const told = []
    const off = native.pageCopies.onUnkept((kind, id) => told.push(`${kind}:${id}`))
    native.pageCopies.put('outbox', 'send-1', null, '{"a":1}')
    native.pageCopies.put('outbox', 'send-2', null, '{"a":1}')
    native.pageCopies.put('outbox', 'send-2', null, '{"a":2}')
    native.pageCopies.put('outbox', 'send-3', null, '{"a":1}')
    native.pageCopies.remove('outbox', 'send-3')
    native.pageCopies.put('draft', 'd-1', null, '{}')
    answers[0](false) // send-1: not kept
    answers[1](false) // send-2's first: a newer one follows
    answers[2](true)
    answers[3](false) // send-3: removed since
    answers[4](true)
    await new Promise(done => setImmediate(done))
    expect(told).toEqual(['outbox:send-1'])
    off()
    native.pageCopies.put('outbox', 'send-4', null, '{}')
    answers[5](false)
    await new Promise(done => setImmediate(done))
    expect(told).toEqual(['outbox:send-1'])
  })

  it('takes those of localStorage only once the app has kept them, the ones it had already staying', () => {
    let listed = kept
    const answers = { 'mail:page-copies': () => listed, 'mail:page-copies-adopt': list => ((listed = [...listed, ...list.filter(c => !listed.some(k => k.kind === c.kind && k.id === c.id))]), true) }
    const { native } = load({ answers })
    expect(native.pageCopies.adopt([{ kind: 'draft', id: 'd-1', account: null, value: 'older' }, { kind: 'removal', id: 'd-3', account: null, value: '{"rev":1}' }])).toBe(true)
    expect(native.pageCopies.list('draft')).toEqual([{ id: 'd-1', value: '{"subject":"Plans"}' }])
    expect(native.pageCopies.list('removal')).toEqual([{ id: 'd-3', value: '{"rev":1}' }])
    answers['mail:page-copies-adopt'] = () => false
    expect(native.pageCopies.adopt([{ kind: 'removal', id: 'd-4', account: null, value: '{}' }])).toBe(false)
    expect(native.pageCopies.list('removal')).toHaveLength(1)
  })

  it('forgets those of an account signed out of, as the app lists them after it deleted its files', () => {
    // A made-up app: what it has, and what a sign-out deletes of it.
    const held = new Map()
    const answers = { 'mail:page-copies': () => [...held.values()] }
    const { native, sent } = load({ answers, invokes: { 'mail:page-copy-put': (kind, id, account, value) => (held.set(id, { kind, id, account, value }), true) } })
    native.pageCopies.put('draft', 'd-1', 'ada@example.org', '{}')
    native.pageCopies.put('draft', 'd-2', 'bob@example.org', '{}')
    // Listed from the files at a reload: the preload doesn't know their accounts.
    const again = load({ answers }).native
    expect(again.pageCopies.list('draft')).toHaveLength(2)
    again.signedOut('imap:ada@example.org', ['ada@example.org'])
    for (const c of held.values()) if (c.account === 'ada@example.org') held.delete(c.id)
    expect(again.pageCopies.list('draft')).toEqual([{ id: 'd-2', value: '{}' }])
    native.signedOut('imap:ada@example.org', ['ada@example.org'])
    expect(native.pageCopies.list('draft')).toEqual([{ id: 'd-2', value: '{}' }])
    expect(sent.at(-1)).toEqual(['mail:signed-out', 'imap:ada@example.org', ['ada@example.org'], null])
  })

  it('a draft the app refused is held as the app has it, its copy before or none', async () => {
    const answers = []
    const { native } = load({ answers: { 'mail:page-copies': () => [] }, invokes: { 'mail:page-copy-put': () => new Promise(done => answers.push(done)) } })
    native.pageCopies.put('draft', 'd-1', null, '{"rev":1}')
    native.pageCopies.put('draft', 'd-1', null, '{"rev":2}')
    native.pageCopies.put('draft', 'd-2', 'ada@example.org', '{"rev":1}')
    answers[0](true)
    answers[1]({ value: '{"rev":1}' }) // the disk refused it: the one before stays
    answers[2]({ value: null }) // of an account signed out of: none
    await new Promise(done => setImmediate(done))
    expect(native.pageCopies.list('draft')).toEqual([{ id: 'd-1', value: '{"rev":1}' }])
  })

  it('an answer to a put the app refused, come after a sign-out, doesn’t bring back a copy the app deleted', async () => {
    // The app refused the put (the disk), answered with the copy it had, then the sign-out deleted that.
    let held = [{ kind: 'draft', id: 'd-1', value: '{"rev":1}' }]
    const answers = []
    const { native } = load({ answers: { 'mail:page-copies': () => held }, invokes: { 'mail:page-copy-put': () => new Promise(done => answers.push(done)) } })
    const told = []
    native.pageCopies.onUnkept((kind, id) => told.push(`${kind}:${id}`))
    expect(native.pageCopies.list('draft')).toHaveLength(1)
    native.pageCopies.put('draft', 'd-1', 'ada@example.org', '{"rev":2}')
    native.signedOut('imap:ada@example.org', ['ada@example.org'])
    held = []
    expect(native.pageCopies.list('draft')).toEqual([])
    answers[0]({ value: '{"rev":1}' })
    await new Promise(done => setImmediate(done))
    expect(native.pageCopies.list('draft')).toEqual([])
    // The page is still told it wasn't kept.
    expect(told).toEqual(['draft:d-1'])
  })

  it('an adopt after a reload holds only what the app kept, not one it dropped as of an account signed out of', () => {
    let kept = [{ kind: 'draft', id: 'd-1', value: '{"rev":1}' }]
    const answers = {
      'mail:page-copies': () => kept,
      // The app keeps d-2, and drops d-3: its account was signed out of.
      'mail:page-copies-adopt': () => ((kept = [...kept, { kind: 'draft', id: 'd-2', value: '{"rev":2}' }]), true),
    }
    const { native } = load({ answers })
    expect(native.pageCopies.list('draft')).toHaveLength(1)
    expect(native.pageCopies.adopt([{ kind: 'draft', id: 'd-2', account: 'bob@example.org', value: '{"rev":2}' }, { kind: 'draft', id: 'd-3', account: 'ada@example.org', value: '{"rev":3}' }])).toBe(true)
    expect(native.pageCopies.list('draft').map(c => c.id)).toEqual(['d-1', 'd-2'])
  })

  it('asks the app to clear the page’s storage, the page waiting for its answer', () => {
    let asked = 0
    const answers = { 'mail:clear-page-storage': () => (asked++, true) }
    const { native, invoked } = load({ answers })
    expect(native.clearPageStorage()).toBe(true)
    answers['mail:clear-page-storage'] = () => (asked++, null)
    expect(native.clearPageStorage()).toBe(false)
    expect(asked).toBe(2)
    expect(invoked).toEqual([])
  })

  it('tells the page of a clear done after the app stopped waiting, with nothing of the app’s event', () => {
    const { native, heard } = load()
    const told = []
    native.onPageStorageCleared((...args) => told.push(args))
    heard['mail:page-storage-cleared']({ sender: 'the app' })
    expect(told).toEqual([[undefined]])
  })

  it('tells the app of a sign-in completed, its id and address lowercased, so it keeps that account’s copies again', () => {
    const { native, sent } = load()
    native.signedIn(['gmail:Ada@Example.org', 'Ada@Example.org', 7, ''])
    native.signedIn('nothing')
    expect(sent).toEqual([['mail:signed-in', ['gmail:ada@example.org', 'ada@example.org'], null], ['mail:signed-in', [], null]])
  })

  it('asks the app for the sign-outs no page said were done (#844)', () => {
    expect(load({ answers: { 'mail:signing-out': () => ['imap:Ada@Example.org'] } }).native.signingOut()).toEqual(['imap:Ada@Example.org'])
    expect(load({ answers: { 'mail:signing-out': () => null } }).native.signingOut()).toEqual([])
  })

  it('tells when an account was signed out of, or is listed as signed in to, and nothing of a sign-in at a time it can’t read (#844)', () => {
    const { native, sent } = load()
    const at = { started: 100, run: 'r', n: 3 }
    native.signedOut('gmail:ada@example.org', ['ada@example.org'], { ...at, more: 1 })
    native.signedIn(['ada@example.org'], at)
    native.signedIn(['ada@example.org'], { started: 'soon' })
    expect(sent.filter(([to]) => to.startsWith('mail:signed-'))).toEqual([
      ['mail:signed-out', 'gmail:ada@example.org', ['ada@example.org'], at],
      ['mail:signed-in', ['ada@example.org'], at],
    ])
  })
})
