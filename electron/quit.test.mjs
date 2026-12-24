import { spawn } from 'node:child_process'
import { EventEmitter, once } from 'node:events'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import guarding from './outbox-guard.cjs'
import flushing from './draft-flush.cjs'
import quitting from './quit.cjs'
const { createOutboxGuard } = guarding
const { createDraftFlush } = flushing
const { GONE_MS, createQuit, outOfFullScreen, quitOnSignals } = quitting

/** The app, as far as quitting goes: Mail's own guard and flush, a service, and a made-up updater. */
function app({ answers = [], page = {}, stage = async () => {}, install = () => {} } = {}) {
  const did = []
  const timers = []
  const asked = []
  const guard = createOutboxGuard(options => {
    did.push('asked')
    asked.push(options.buttons[1])
    const answer = answers.shift()
    return typeof answer === 'function' ? answer() : answer
  })
  const flush = createDraftFlush({ timeoutMs: 50 })
  const web = {
    isDestroyed: () => false,
    send: (_, id) => {
      did.push('drafts saved')
      page.onFlush?.()
      queueMicrotask(() => flush.done(id, [], 0))
    },
  }
  const step = name => () => void did.push(name)
  const q = createQuit({
    mayLeave: (leaving, meanwhile) => guard.mayLeave(leaving, meanwhile),
    keepsAll: () => guard.keepsAll,
    leaving: step('leaving'),
    stayed: step('stayed'),
    saveDrafts: async () => {
      await flush.flush(web)
      await page.saving
    },
    hide: step('hidden'),
    stopService: async () => {
      await page.stopping?.()
      did.push('service stopped')
    },
    stopped: step('stopped'),
    quit: () => quit(),
    exit: step('exit'),
    notInstalled: step('not installed'),
    logError: () => did.push('error'),
    timers: { setTimeout: (fn, ms) => void timers.push([fn, ms]) },
  })
  // As Electron: app.quit() asks before-quit at once, and goes when nothing prevents it.
  function quit() {
    let prevented = false
    q.beforeQuit({ preventDefault: () => (prevented = true) })
    if (!prevented) did.push('gone')
  }
  const restart = () =>
    q.restartToUpdate({
      stage: async () => {
        did.push('staged')
        await stage()
      },
      install: () => {
        did.push('installed')
        install()
        quit()
      },
    })
  /** Mail's window, as main.cjs connects it: `last` off a Mac, where Mail goes with it. */
  function close({ last = true } = {}) {
    let prevented = false
    q.beforeClose({ preventDefault: () => (prevented = true) }, {
      last,
      saveDrafts: () => flush.flush(web),
      close: () => close({ last }),
    })
    if (prevented) return
    did.push(q.windowGoing ? 'window closed' : 'window closed, as if a fault')
    guard.reset()
    q.closed()
  }
  return { did, q, guard, quit, close, restart, timers, asked, settled: () => new Promise(resolve => setTimeout(resolve, 10)) }
}

describe('quitting', () => {
  it('saves the drafts, then stops the service, then goes, and installs nothing', async () => {
    const a = app()
    a.quit()
    await a.settled()
    // Hidden first: nothing can be sent or written while the service stops.
    expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
  })

  it('cancelled at the Outbox’s question, leaves everything running', async () => {
    const a = app({ answers: [0] })
    a.guard.report(1)
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['asked', 'stayed'])
  })

  it('asks about a message sent while the drafts were being saved, with the service still there', async () => {
    const page = {}
    const a = app({ answers: [0], page })
    page.onFlush = () => a.guard.report(1)
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'asked', 'stayed'])
    // Once it has gone, quitting works as ever.
    page.onFlush = null
    a.guard.report(0)
    a.quit()
    await a.settled()
    expect(a.did.slice(4)).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
  })

  it('asked twice, goes once', async () => {
    const a = app()
    a.quit()
    a.quit()
    await a.settled()
    expect(a.did.filter(d => d === 'leaving' || d === 'gone')).toEqual(['leaving', 'gone'])
  })

  it('goes though the service can’t be stopped, or something holds its windows open: hidden, it would be out of reach', async () => {
    const a = app({ page: { stopping: () => new Promise(() => {}) } })
    a.quit()
    await a.settled()
    expect(a.did.at(-1)).toBe('hidden')
    expect(a.timers.map(([, ms]) => ms)).toEqual([GONE_MS])
    a.timers[0][0]()
    await a.settled()
    expect(a.did.slice(-3)).toEqual(['error', 'stopped', 'gone'])
    expect(a.timers.map(([, ms]) => ms)).toEqual([GONE_MS, GONE_MS])
    a.timers[1][0]()
    expect(a.did.at(-1)).toBe('exit')
  })

  it('takes a Mac’s window out of full screen before it is hidden, and waits for that a moment at most', async () => {
    const window = () => Object.assign(new EventEmitter(), { full: true, isDestroyed: () => false, isFullScreen() { return this.full }, setFullScreen(on) { this.full = on } })
    for (const end of [win => win.emit('leave-full-screen'), win => win.emit('closed'), (_, timers) => timers[0]()]) {
      const win = window()
      const timers = []
      let out = false
      const going = outOfFullScreen(win, { platform: 'darwin', timers: { setTimeout: fn => timers.push(fn), clearTimeout: () => {} } }).then(() => (out = true))
      await Promise.resolve()
      expect([win.full, out]).toEqual([false, false])
      end(win, timers)
      await going
    }
    const win = window()
    await outOfFullScreen(win, { platform: 'linux' })
    expect(win.full).toBe(true)
    await outOfFullScreen(null, { platform: 'darwin' })
    await outOfFullScreen(Object.assign(window(), { full: false, setFullScreen: () => { throw new Error('in no full screen') } }), { platform: 'darwin' })
  })

  it('lets the window close while the service stops: its drafts are saved, and nothing is left to ask', async () => {
    const a = app({ page: { stopping: async () => a.close() } })
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden', 'window closed', 'service stopped', 'stopped', 'gone'])
  })

  it('goes even when a step fails', async () => {
    const a = app({ page: { stopping: async () => { throw new Error('no') } } })
    a.quit()
    await a.settled()
    expect(a.did.slice(-3)).toEqual(['error', 'stopped', 'gone'])
  })
})

describe('closing Mail’s window', () => {
  const quits = ['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone']

  it('off a Mac is a quit, and asks as a close', async () => {
    const a = app({ answers: [1] })
    a.guard.report(1)
    a.close()
    await a.settled()
    expect(a.did).toEqual(['asked', ...quits])
    expect(a.asked).toEqual(['Close anyway'])
    // As app.quit() then closes it: nothing more to ask or save.
    a.close()
    expect(a.did.at(-1)).toBe('window closed')
  })

  it('off a Mac, cancelled, leaves all as it was, and the next quit asks as a quit', async () => {
    const a = app({ answers: [0, 0] })
    a.guard.report(1)
    a.close()
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['asked', 'stayed', 'asked', 'stayed'])
    expect(a.asked).toEqual(['Close anyway', 'Quit anyway'])
  })

  it('off a Mac, called off once the drafts were saved, has the next one save them again', async () => {
    const page = { onFlush: () => a.guard.report(1) }
    const a = app({ answers: [0], page })
    a.close()
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'asked', 'stayed'])
    page.onFlush = null
    a.guard.report(0)
    a.close()
    await a.settled()
    expect(a.did.slice(4)).toEqual(quits)
  })

  it('on a Mac asks and saves the same way, and Mail goes on; the next window is asked about anew', async () => {
    const a = app({ answers: [1, 0] })
    a.guard.report(1)
    a.close({ last: false })
    a.close({ last: false })
    expect(a.q.windowGoing).toBe(false)
    await a.settled()
    expect(a.did).toEqual(['asked', 'drafts saved', 'window closed'])
    expect([a.q.underway, a.q.windowGoing]).toEqual([false, false])
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did.slice(3)).toEqual(['asked'])
    expect(a.asked).toEqual(['Close anyway', 'Close anyway'])
  })

  it('on a Mac asks about one sent as the drafts are saved; cancelled, the window stays and saves them at the next close', async () => {
    const page = { onFlush: () => a.guard.report(1) }
    const a = app({ answers: [0], page })
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['drafts saved', 'asked'])
    expect(a.q.windowGoing).toBe(false)
    page.onFlush = null
    a.guard.report(0)
    a.close({ last: false })
    await a.settled()
    expect(a.did.slice(2)).toEqual(['drafts saved', 'window closed'])
  })

  it('on a Mac, a window gone as its drafts are saved asks nothing of the next one', async () => {
    const a = app()
    a.close({ last: false })
    a.q.closed()
    a.guard.report(1)
    await a.settled()
    expect(a.did).toEqual(['drafts saved'])
    expect(a.q.windowGoing).toBe(false)
  })

  it('on a Mac, a quit as the window closes asks nothing twice, and the window goes with Mail', async () => {
    for (const stage of [null, () => new Promise(() => {})]) {
      const a = app({ answers: [1], stage })
      // An update being made ready too, asked for before the message was sent.
      if (stage) void a.restart()
      a.guard.report(1)
      a.close({ last: false })
      a.quit()
      await a.settled()
      expect(a.did.filter(d => d === 'asked')).toHaveLength(1)
      expect(a.did).not.toContain('window closed')
      expect(a.did.at(-1)).toBe('gone')
    }
  })
})

describe('called off', () => {
  it('then does what waited for that, the last given, and only then', async () => {
    const page = { onFlush: () => a.guard.report(1) }
    const a = app({ answers: [0], page })
    expect(a.q.onceStayed(() => a.did.push('never'))).toBe(false)
    a.quit()
    expect(a.q.onceStayed(() => a.did.push('first'))).toBe(true)
    expect(a.q.onceStayed(() => a.did.push('service gone, said'))).toBe(true)
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'asked', 'stayed', 'service gone, said'])
  })

  it('a quit asked for while the question is open settles it: the other answer changes nothing', async () => {
    for (const late of [0, 1]) {
      let a = null
      a = app({ answers: [() => (a.quit(), late), 1] })
      a.guard.report(1)
      a.quit()
      await a.settled()
      expect(a.did).toEqual(['asked', 'asked', 'leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
      a = app({ answers: [() => (a.quit(), late), 0] })
      a.guard.report(1)
      a.quit()
      await a.settled()
      expect(a.did).toEqual(['asked', 'asked', 'stayed'])
    }
  })
})

describe('while a question is open', () => {
  const went = ['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone']

  it('a quit from outside, as Restart to update asks, goes on by itself: the restart gives way, whatever is answered', async () => {
    for (const late of [0, 1]) {
      let s
      const page = { stopping: async () => void a.did.push(`underway: ${a.q.underway}`) }
      const a = app({ page, answers: [() => (s.send('SIGTERM'), late)] })
      s = signalled(a)
      a.guard.report(1)
      await expect(a.restart()).resolves.toBe('stayed')
      await a.settled()
      expect(a.did).toEqual(['asked', 'leaving', 'drafts saved', 'hidden', 'underway: true', ...went.slice(3)])
    }
  })

  it('a quit from outside, as a restart asks once its update is ready, goes on; Cancel still installs nothing', async () => {
    for (const late of [0, 1]) {
      let s
      const a = app({ stage: async () => a.guard.report(1), answers: [() => (s.send('SIGTERM'), late)] })
      s = signalled(a)
      await a.restart()
      await a.settled()
      expect(a.did.includes('installed')).toBe(late === 1)
      expect(a.did.at(-1)).toBe('gone')
    }
  })

  it('about one sent as the drafts were saved, another close doesn’t go through: Cancel keeps the window', async () => {
    for (const last of [true, false]) {
      const page = { onFlush: () => a.guard.report(1) }
      const a = app({ page, answers: [() => (a.close({ last }), 0)] })
      a.close({ last })
      await a.settled()
      expect(a.did).toEqual(last ? ['leaving', 'drafts saved', 'asked', 'stayed'] : ['drafts saved', 'asked'])
    }
  })

  it('asks nothing more once a quit from outside has settled it, though one was sent too (#539)', async () => {
    let s
    const a = app({ answers: [() => (s.send('SIGTERM'), a.guard.report(2), 1)] })
    s = signalled(a)
    a.guard.report(1)
    await expect(a.restart()).resolves.toBe('stayed')
    await a.settled()
    expect(a.did).toEqual(['asked', ...went])
  })

  it('asks nothing again that a question asked meanwhile has settled (#539)', async () => {
    const a = app({ answers: [() => (a.guard.report(2), a.quit(), 1), 1] })
    a.guard.report(1)
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['asked', 'asked', ...went])
    const b = app({ answers: [() => (b.guard.report(2), b.quit(), 1), 0] })
    b.guard.report(1)
    b.quit()
    await b.settled()
    expect(b.did).toEqual(['asked', 'asked', 'stayed'])
  })

  it('from outside, Cancel at a draft too large to save stays, unless it was saved meanwhile (#539)', async () => {
    for (const saved of [false, true]) {
      const a = app({ answers: [() => (saved && a.guard.report(1, 0), 0)] })
      a.guard.report(1, 1)
      signalled(a).send('SIGTERM')
      await a.settled()
      expect(a.did).toEqual(['asked', ...(saved ? went : ['stayed'])])
    }
  })

  it('about one sent as the drafts were saved, a quit from outside goes on: Cancel installs nothing, and stays only if something would be lost (#539)', async () => {
    for (const [large, restart] of [[0, false], [0, true], [1, false]]) {
      let s
      const page = { onFlush: () => a.guard.report(1, large) }
      const a = app({ page, answers: [() => (s.send('SIGTERM'), 0)] })
      s = signalled(a)
      if (restart) await a.restart()
      else a.quit()
      await a.settled()
      expect(a.did).toEqual([...(restart ? ['staged'] : []), 'leaving', 'drafts saved', 'asked', ...(large ? ['stayed'] : went.slice(2))])
    }
  })

  it('on a Mac, another close as the window’s is asked about saves the drafts once', async () => {
    const a = app({ answers: [() => (a.close({ last: false }), 1), 1] })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['asked', 'asked', 'drafts saved', 'window closed'])
  })

  it('on a Mac, another close agreed to as the window’s is asked about settles it; one sent since is asked about once the drafts are saved (#539)', async () => {
    const a = app({ answers: [() => (a.close({ last: false }), a.guard.report(2), 1), 1, 0] })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['asked', 'asked', 'drafts saved', 'asked'])
  })

  it('on a Mac, a window’s close agreed to as Restart to update asks doesn’t settle that: one sent since is asked about (#539)', async () => {
    const a = app({ answers: [() => (a.close({ last: false }), a.guard.report(2), 1), 1, 0] })
    a.guard.report(1)
    await expect(a.restart()).resolves.toBe('stayed')
    expect(a.did.slice(0, 4)).toEqual(['asked', 'asked', 'drafts saved', 'asked'])
    expect(a.did).not.toContain('staged')
  })

  it('on a Mac, a restart asked for as the window’s close is asked about settles nothing for it: one sent then is asked about (#539)', async () => {
    const a = app({ stage: () => new Promise(() => {}), answers: [() => (void a.restart(), a.guard.report(2), 1), 1, 0] })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['asked', 'asked', 'staged', 'asked'])
    // Unless it was agreed to for the restart.
    const b = app({ stage: () => new Promise(() => {}), answers: [() => (b.guard.report(2), void b.restart(), 1), 1] })
    b.guard.report(1)
    b.close({ last: false })
    await b.settled()
    expect(b.did).toEqual(['asked', 'asked', 'staged', 'drafts saved', 'window closed'])
  })

  it('on a Mac, a quit as the window’s close is asked about takes the window with it, whatever is answered', async () => {
    for (const late of [0, 1]) {
      const a = app({ answers: [() => (a.quit(), late), 1] })
      a.guard.report(1)
      a.close({ last: false })
      await a.settled()
      expect(a.did).toEqual(['asked', 'asked', ...went])
    }
    // And as it is asked about one sent while its drafts were saved.
    for (const late of [0, 1]) {
      const page = { onFlush: () => (a.guard.report(1), (page.onFlush = null)) }
      const a = app({ page, answers: [() => (a.quit(), late), 1] })
      a.close({ last: false })
      await a.settled()
      expect(a.did).toEqual(['drafts saved', 'asked', 'asked', ...went])
    }
  })
})

describe('restart to update', () => {
  it('with a draft open: saves it, stops the service, and only then installs', async () => {
    const a = app()
    await expect(a.restart()).resolves.toBe('leaving')
    await a.settled()
    expect(a.did).toEqual(['staged', 'leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'installed', 'gone'])
  })

  it('is past asking once the service has stopped, and not before', async () => {
    const page = {}
    const a = app({ page })
    page.stopping = async () => a.did.push(`stopped: ${a.q.stopped}, installing: ${a.q.installing}`)
    await a.restart()
    await a.settled()
    expect(a.did).toContain('stopped: false, installing: true')
    expect(a.q.stopped).toBe(true)
  })

  it('asks about a message sent as the update is made ready, after Quit anyway for another', async () => {
    let a = null
    a = app({ answers: [1, 0], stage: async () => a.guard.report(2) })
    a.guard.report(1)
    await expect(a.restart()).resolves.toBe('stayed')
    expect(a.did).toEqual(['asked', 'staged', 'asked', 'stayed'])
  })

  it('with a message being sent: asks first, and Cancel installs nothing, then or at a later quit', async () => {
    const a = app({ answers: [0] })
    a.guard.report(1)
    await expect(a.restart()).resolves.toBe('stayed')
    expect(a.did).toEqual(['asked'])
    a.guard.report(0)
    a.quit()
    await a.settled()
    expect(a.did).not.toContain('installed')
    expect(a.did.at(-1)).toBe('gone')
  })

  it('with a message being sent, and Quit anyway: asked once, then installed', async () => {
    const a = app({ answers: [1] })
    a.guard.report(1)
    await a.restart()
    await a.settled()
    expect(a.did.filter(d => d === 'asked')).toHaveLength(1)
    expect(a.did.at(-2)).toBe('installed')
  })

  it('asks of a message sent as the update is made ready, and as the drafts are saved', async () => {
    let a = null
    a = app({ answers: [0], stage: async () => a.guard.report(1) })
    await expect(a.restart()).resolves.toBe('stayed')
    expect(a.did).toEqual(['staged', 'asked', 'stayed'])

    const page = {}
    a = app({ answers: [0], page })
    page.onFlush = () => a.guard.report(1)
    await expect(a.restart()).resolves.toBe('leaving')
    await a.settled()
    expect(a.did).toEqual(['staged', 'leaving', 'drafts saved', 'asked', 'stayed'])
  })

  it('is called off by Cancel at a quit’s question while the update is made ready', async () => {
    let made = null
    const a = app({ answers: [0], stage: () => new Promise(resolve => (made = resolve)) })
    const restarting = a.restart()
    a.guard.report(1)
    a.quit()
    expect(a.did).toEqual(['staged', 'asked', 'stayed'])
    // The message goes, so nothing would ask again.
    a.guard.report(0)
    made()
    await expect(restarting).resolves.toBe('stayed')
    await a.settled()
    expect(a.did).toEqual(['staged', 'asked', 'stayed'])
  })

  it('leaves Mail running when the update can’t be made ready, and asks again before messages are lost later', async () => {
    const a = app({ answers: [1, 0], stage: async () => { throw new Error('another signature') } })
    a.guard.report(1)
    await expect(a.restart()).resolves.toBe('failed')
    expect(a.did).toEqual(['asked', 'staged', 'error'])
    a.quit()
    await a.settled()
    expect(a.did.slice(3)).toEqual(['asked', 'stayed'])
  })

  it('doesn’t leave Mail half stopped when the installer fails or never takes over', async () => {
    const a = app({ install: () => { throw new Error('refused') } })
    await a.restart()
    await a.settled()
    expect(a.did.slice(-2)).toEqual(['error', 'not installed'])
    const b = app()
    await b.restart()
    await b.settled()
    // After the service's own.
    b.timers.at(-1)[0]()
    expect(b.did.at(-1)).toBe('not installed')
  })
})

/** The app's signals, as main.cjs connects them: a made-up process to send them, and what they log. */
function signalled(a) {
  const process = new EventEmitter()
  const logged = []
  quitOnSignals({ on: (signal, fn) => process.on(signal, fn), quitting: a.q, log: line => logged.push(line) })
  return { send: signal => process.emit(signal), logged }
}

describe('a SIGTERM or SIGINT from outside (#489)', () => {
  for (const signal of ['SIGTERM', 'SIGINT']) {
    it(`${signal} quits as any quit does: the drafts saved, then the service stopped, then gone`, async () => {
      const a = app()
      const s = signalled(a)
      s.send(signal)
      await a.settled()
      expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
      expect(s.logged).toEqual([`${signal}: quitting`])
    })
  }

  it('asks nothing about messages waiting, nor does a quit by hand it comes in the middle of (#494)', async () => {
    const a = app()
    a.guard.report(1)
    signalled(a).send('SIGTERM')
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])

    let s
    const page = { onFlush: () => (b.guard.report(1), s.send('SIGTERM')) }
    const b = app({ page })
    s = signalled(b)
    b.quit()
    await b.settled()
    expect(b.did).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
  })

  it('another while Mail quits neither quits again nor cuts it short', async () => {
    let stop
    const page = { stopping: () => new Promise(resolve => (stop = resolve)) }
    const a = app({ page })
    const s = signalled(a)
    s.send('SIGTERM')
    await a.settled()
    s.send('SIGTERM')
    s.send('SIGINT')
    expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden'])
    stop()
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
    expect(s.logged).toEqual(['SIGTERM: quitting', 'SIGTERM: already quitting', 'SIGINT: already quitting'])
  })

  it('nor once the service has stopped, as an update installs', async () => {
    let installing
    const a = app()
    const s = signalled(a)
    void a.q.restartToUpdate({ stage: async () => {}, install: () => (installing = a.did.length) })
    await a.settled()
    expect(a.q.stopped).toBe(true)
    s.send('SIGTERM')
    expect(a.did.slice(installing)).toEqual([])
    expect(s.logged).toEqual(['SIGTERM: already quitting'])
  })

  it('still asks nothing when an update fails to be made ready meanwhile (#494)', async () => {
    let s
    let saved
    // The drafts are still being saved as the update fails.
    const a = app({ page: { saving: new Promise(resolve => (saved = resolve)) }, stage: async () => (a.guard.report(1), s.send('SIGTERM'), Promise.reject(new Error('full'))) })
    s = signalled(a)
    await expect(a.restart()).resolves.toBe('failed')
    expect(a.did).not.toContain('hidden')
    saved()
    await a.settled()
    expect(a.did).not.toContain('asked')
    expect(a.did.at(-1)).toBe('gone')
  })

  it('asks about a draft too large to save, as Quit does; cancelled, the next one asks again', async () => {
    const a = app({ answers: [0, 1] })
    const s = signalled(a)
    a.guard.report(1, 1)
    s.send('SIGTERM')
    await a.settled()
    expect(a.did).toEqual(['asked', 'stayed'])
    s.send('SIGTERM')
    await a.settled()
    expect(a.did).toEqual(['asked', 'stayed', 'asked', 'leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone'])
  })
})

/**
 * Whatever happens while Mail quits or restarts to update, in any order: each step of it finishes only when the run says
 * so, and between any two a person, the page or the system does something. Seeded, so a failure says which run it was.
 */
describe('quitting, in any order', () => {
  const tick = () => new Promise(resolve => setImmediate(resolve))
  const SEEDS = Number(process.env.MAIL_QUIT_SEEDS) || 1500

  async function run(seed, last) {
    let n = seed
    const random = below => ((n = (Math.imul(n, 1103515245) + 12345) >>> 0), (n >>> 16) % below)
    const did = []
    const say = what => void did.push(what)
    // Kept, not thrown: quitting goes on past a step that throws.
    const wrongs = []
    const wrong = why => void wrongs.push(`Run ${seed}: ${why}: ${did.join(', ')}`)
    /** The steps under way: each ends when the run picks it. */
    const ends = []
    const step = (what, outcomes = [null]) => {
      say(what)
      return new Promise((resolve, reject) => ends.push(() => {
        const error = outcomes[random(outcomes.length)]
        say(`${what}: ${error ? 'failed' : 'done'}`)
        error ? reject(error) : resolve()
      }))
    }
    const timers = []
    let waiting = 0 // in the Outbox
    let agreed = 0 // of those, left by a Quit anyway
    let asked = false // a restart, not called off since
    let hidden = false
    let gone = false
    let kept = false
    let mustGo = false
    let restartAsks = false // a question now is a restart's own
    let restarts = 0
    let depth = 0 // of questions open
    let yeses = 0
    let closing = false // the window, alone, its drafts being saved
    let open = true // Mail's window; closed alone on a Mac, and opened again
    let button = 'ready'
    const guard = createOutboxGuard(options => {
      if (hidden) wrong('a question on a hidden window')
      say('a question')
      if (mustGo) wrong('a question after a SIGTERM')
      const ofRestart = restartAsks
      // Other things, as it is open.
      let agreedMeanwhile = false
      const about = waiting
      const restartsThen = restarts
      for (let more = 0; more < 3; more++) {
        if (depth >= 2 || random(3) !== 0) continue
        depth++
        const before = yeses
        const name = ['quit', 'close', 'SIGTERM', 'restart', 'send', 'one goes', 'the page dies'][random(7)]
        say(`${name} meanwhile`)
        restartAsks = false
        events[name]()
        agreedMeanwhile ||= yeses !== before
        depth--
        restartAsks = ofRestart
      }
      const yes = random(2)
      yeses += yes
      // Its own answer, after a Cancel at another question while it was open.
      if (yes && ofRestart) asked = true
      say(yes ? 'Quit anyway' : 'Cancel')
      // What was agreed to for a window now closing, or for Mail now quitting, holds, whatever is answered to a question from before.
      agreed = Math.max(yes ? Math.min(about, waiting) : 0, agreedMeanwhile || closing || q.underway ? agreed : 0)
      // On a Mac a close called off is the window's alone: a restart asks again itself. Nor is one asked for since the question opened.
      if (!yes && !agreedMeanwhile && restarts === restartsThen && (last || options.buttons[1] === 'Quit anyway')) asked = false
      return yes
    })
    const outbox = next => {
      waiting = next
      agreed = Math.min(agreed, waiting)
      guard.report(waiting)
    }
    const quit = () => {
      let prevented = false
      q.beforeQuit({ preventDefault: () => (prevented = true) })
      if (!prevented) gone = true
    }
    const q = createQuit({
      mayLeave: (leaving, meanwhile) => guard.mayLeave(leaving, meanwhile),
      keepsAll: () => guard.keepsAll,
      stayed: () => {
        button = button === 'restarting' ? 'ready' : button
        if (!closing) agreed = 0
      },
      saveDrafts: () => step('saving drafts'),
      hide: () => void (hidden = true),
      stopService: leaving => {
        if (!hidden) wrong('the service stops under a window in use')
        if (!q.underway) wrong('the service stops with Mail not quitting')
        // From outside, each is kept for the next start.
        kept = leaving.outside
        if (waiting > agreed && !kept) wrong('a message dropped without a yes')
        return step('stopping', [null, null, new Error('no')])
      },
      quit,
      notInstalled: () => void (gone = true),
      timers: { setTimeout: fn => void timers.push(fn) },
    })
    const restart = async () => {
      if (button !== 'ready') return
      button = 'restarting'
      asked = true
      const mine = ++restarts
      restartAsks = true
      const going = q.restartToUpdate({
        stage: () => step('staging', [null, null, new Error('another signature')]),
        install: () => {
          if (!asked) wrong('installed after Cancel')
          if (!q.stopped) wrong('installed before all had stopped')
          say('installing')
          const how = random(3)
          if (how === 0) throw new Error('refused')
          if (how === 1) quit()
        },
      })
      restartAsks = false
      const went = await going
      // Agreed to for a restart that isn't coming, unless for the window's close too, or a restart asked for since.
      if (went === 'failed' && mine === restarts && !q.underway && !closing) agreed = 0
      if (went !== 'leaving' && button === 'restarting') button = went === 'failed' ? 'stuck' : 'ready'
    }
    const close = () => {
      if (!open || gone) return
      let prevented = false
      q.beforeClose({ preventDefault: () => (prevented = true) }, { last, saveDrafts: () => ((closing = true), step('saving the window’s drafts').finally(() => (closing = false))), close })
      if (prevented) return
      if (waiting > agreed && !kept) wrong('a message dropped with its window without a yes')
      say('window closed')
      open = false
      guard.reset()
      waiting = agreed = 0
      q.closed()
    }
    const events = {
      quit,
      SIGTERM: () => {
        mustGo = true // Here each message is kept, so nothing would be lost.
        q.fromOutside()
      },
      close,
      open: () => void (open = true),
      restart: () => void (hidden || !open || restart()),
      send: () => void (hidden || !open || outbox(waiting + 1)),
      'one goes': () => void (waiting && outbox(waiting - 1)),
      'the page dies': () => {
        guard.gone()
        waiting = agreed = 0
      },
    }
    const names = Object.keys(events)
    for (let i = 0; i < 25 && !gone; i++) {
      if (ends.length && random(3) === 0) ends.splice(random(ends.length), 1)[0]()
      else {
        const name = names[random(names.length)]
        say(name)
        events[name]()
      }
      await tick()
    }
    // Left alone, every step ends: Mail is gone, or open with nothing under way.
    while (ends.length && !gone) {
      ends.shift()()
      await tick()
    }
    if (!gone) for (const fn of timers) fn()
    if (!gone && (hidden || q.stopped)) wrong('a hidden window with no way back')
    if (!gone && mustGo) wrong('a SIGTERM came to nothing')
    if (!gone && q.windowGoing) wrong('a window for ever closing')
    if (!gone && button === 'restarting') wrong('Restarting… for ever')
    expect(wrongs).toEqual([])
    return did
  }

  it('drops no message without a yes, installs nothing after Cancel, and ends gone or open', async () => {
    const seen = new Set()
    for (let seed = 1; seed <= SEEDS; seed++) for (const last of [true, false]) for (const what of await run(seed, last)) seen.add(what)
    expect([...seen]).toEqual(expect.arrayContaining(['Cancel', 'Quit anyway', 'staging: failed', 'stopping: failed', 'installing', 'window closed', 'SIGTERM meanwhile', 'close meanwhile', 'restart meanwhile', 'send meanwhile']))
  })
})

describe('started from a terminal that has closed', () => {
  // As main.cjs logs: each line printed, an uncaught exception's too.
  const mail = fix => `
    ${fix ? `require(${JSON.stringify(join(import.meta.dirname, 'quit.cjs'))}).printsToNobody()` : ''}
    let caught = 0
    process.on('uncaughtException', error => { if (++caught === 20) process.exit(3); console.error(error) })
    process.stdin.on('end', () => { let n = 0; setInterval(() => { console.log('a line'); console.error('another'); if (++n === 20) process.exit(caught ? 4 : 0) }, 5) }).resume()
    console.log('up')`
  const ends = async fix => {
    const it = spawn(process.execPath, ['-e', mail(fix)], { stdio: 'pipe' })
    await once(it.stdout, 'data')
    it.stdout.destroy()
    it.stderr.destroy()
    it.stdin.end()
    return (await once(it, 'exit'))[0]
  }

  it('prints to nobody, and goes on to its end', async () => expect(await ends(true)).toBe(0))
  it('would fail on its own log for ever otherwise', async () => expect(await ends(false)).toBe(3))
})
