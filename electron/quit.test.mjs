import { spawn } from 'node:child_process'
import { EventEmitter, once } from 'node:events'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'
import guarding from './outbox-guard.cjs'
import flushing from './draft-flush.cjs'
import life from './page-life.cjs'
import quitting from './quit.cjs'
const { createOutboxGuard } = guarding
const { createDraftFlush } = flushing
const { GONE_MS, createQuit, outOfFullScreen, quitOnSignals } = quitting

/**
 * Whatever is under way here done, or waiting for what never comes: turns of the event loop, never a time, which a
 * computer held up for that long would have pass with nothing done (#726). Quitting takes a handful of them.
 */
const turns = async (count = 50) => {
  for (let i = 0; i < count; i++) await new Promise(resolve => setImmediate(resolve))
}

/** The app, as far as quitting goes: Mail's own guard and flush, a service, and a made-up updater. */
function app({ answers = [], page = {}, stage = async () => {}, install = () => {} } = {}) {
  const did = []
  const timers = []
  const asked = []
  // Each answer a button, or what happens while the question is open, giving one; with none left, nobody answers.
  const guard = createOutboxGuard((options, signal) => new Promise(resolve => {
    did.push('asked')
    asked.push(options.buttons[1])
    // The dialog itself goes a moment later.
    signal.addEventListener('abort', () => (did.push('question closed'), void turns(3).then(() => resolve(0))))
    if (!answers.length) return
    const answer = answers.shift()
    setImmediate(() => resolve(typeof answer === 'function' ? answer() : answer))
  }))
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
    outbox: guard,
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
      // Later, as a Mac leaving full screen first has it.
      close: () => setImmediate(() => close({ last })),
    })
    if (prevented) return
    did.push('window closed')
    guard.reset()
    q.closed()
  }
  return { did, q, guard, quit, close, restart, timers, asked, settled: () => turns() }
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
    await a.settled()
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

  it('on a Mac, a quit as the window closes asks nothing twice, and the window goes with Mail', async () => {
    for (const stage of [null, () => new Promise(() => {})]) {
      // As its drafts are saved, once it was agreed to.
      const page = { onFlush: () => ((page.onFlush = null), a.quit()) }
      const a = app({ answers: [1], stage, page })
      // An update being made ready too, asked for before the message was sent.
      if (stage) void a.restart()
      await a.settled()
      a.guard.report(1)
      a.close({ last: false })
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
    expect(a.q.onceAnswered(() => a.did.push('never'))).toBe(false)
    a.quit()
    expect(a.q.onceAnswered(() => a.did.push('first'))).toBe(true)
    expect(a.q.onceAnswered(() => a.did.push('service gone, said'))).toBe(true)
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'asked', 'stayed', 'service gone, said'])
  })

  it('so too of what waited for a question’s answer, whichever it is, unless Mail goes', async () => {
    for (const [ask, answer, then] of [['quit', 0, true], ['quit', 1, false], ['restart', 0, true], ['restart', 1, true], ['close', 0, true], ['close', 1, true]]) {
      const a = app({ answers: [() => (a.q.onceAnswered(() => a.did.push('service gone, said')), answer)], stage: () => new Promise(() => {}) })
      a.guard.report(1)
      void a[ask]({ last: false })
      await a.settled()
      expect([ask, answer, a.did.includes('service gone, said')]).toEqual([ask, answer, then])
    }
  })
})

describe('while a question is open (#541)', () => {
  const went = ['leaving', 'drafts saved', 'hidden', 'service stopped', 'stopped', 'gone']

  it('another quit, close or restart asks nothing more: the question is there to be answered', async () => {
    for (const answer of [0, 1]) {
      const a = app({ answers: [() => (a.quit(), a.close(), void a.restart(), answer)] })
      a.guard.report(1)
      a.quit()
      expect([a.q.asking, a.q.underway]).toEqual([true, false])
      await a.settled()
      expect(a.did).toEqual(['asked', ...(answer ? went : ['stayed'])])
      expect(a.q.asking).toBe(false)
    }
  })

  it('a quit from outside closes it, whatever it was asked for, and Mail goes: nobody may be there', async () => {
    for (const ask of ['quit', 'close', 'restart']) {
      for (const last of [true, false]) {
        const a = app()
        a.guard.report(1)
        void a[ask]({ last })
        await a.settled()
        expect(a.did).toEqual(['asked'])
        signalled(a).send('SIGTERM')
        await a.settled()
        expect(a.did).toEqual(['asked', 'question closed', ...went])
      }
    }
  })

  it('and so of one sent as the drafts were saved, or once an update is ready, which isn’t installed', async () => {
    for (const restart of [false, true]) {
      const page = { onFlush: () => a.guard.report(1) }
      const a = app({ page })
      void (restart ? a.restart() : a.quit())
      await a.settled()
      signalled(a).send('SIGTERM')
      await a.settled()
      expect(a.did).toEqual([...(restart ? ['staged'] : []), 'leaving', 'drafts saved', 'asked', 'question closed', ...went.slice(2)])
    }
    const b = app({ stage: async () => b.guard.report(1) })
    void b.restart()
    await b.settled()
    signalled(b).send('SIGTERM')
    await b.settled()
    expect(b.did).toEqual(['staged', 'asked', 'question closed', ...went])
  })

  it('from outside, it stays open while something would be lost, and closes once nothing would', async () => {
    const a = app()
    const s = signalled(a)
    a.guard.report(1, 1)
    a.quit()
    s.send('SIGTERM')
    a.guard.report(2, 1)
    a.q.recheck()
    await a.settled()
    expect(a.did).toEqual(['asked'])
    a.guard.report(2, 0)
    a.q.recheck()
    await a.settled()
    expect(a.did).toEqual(['asked', 'question closed', ...went])
  })

  it('a change in what waits doesn’t close a question the person is there for', async () => {
    const a = app()
    a.guard.report(1, 1)
    a.quit()
    a.guard.report(1)
    a.q.recheck()
    await a.settled()
    expect(a.did).toEqual(['asked'])
  })

  it('one sent meanwhile is asked about next; those that go aren’t (#539)', async () => {
    const a = app({ answers: [() => (a.guard.report(2), 1), 1] })
    a.guard.report(1)
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['asked', 'asked', ...went])
    const b = app({ answers: [() => (b.guard.report(1), 1)] })
    b.guard.report(2)
    b.quit()
    await b.settled()
    expect(b.did).toEqual(['asked', ...went])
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

  it('on a Mac, a quit takes the place of the window’s question, the first or the one after its drafts are saved', async () => {
    const a = app({ answers: [() => (a.quit(), 1), 1] })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['asked', 'question closed', 'asked', ...went])
    expect(a.asked).toEqual(['Close anyway', 'Quit anyway'])
    const page = { onFlush: () => (b.guard.report(1), (page.onFlush = null)) }
    const b = app({ page, answers: [() => (b.quit(), 1), 0] })
    b.close({ last: false })
    await b.settled()
    // Called off: the window stays, and closes as ever.
    expect(b.did).toEqual(['drafts saved', 'asked', 'question closed', 'asked', 'stayed'])
    expect(b.q.windowGoing).toBe(false)
    b.guard.report(0)
    b.close({ last: false })
    await b.settled()
    expect(b.did.slice(5)).toEqual(['drafts saved', 'window closed'])
  })

  it('on a Mac, what comes up as the window’s drafts are saved, with no question open, waits until it has closed', async () => {
    const page = { onFlush: () => (held = a.q.onceAnswered(() => a.did.push('service gone, said'))) }
    let held = null
    const a = app({ page })
    a.close({ last: false })
    await a.settled()
    expect(held).toBe(true)
    expect(a.did).toEqual(['drafts saved', 'window closed', 'service gone, said'])
  })

  it('on a Mac, what waited for the window’s answer waits for the quit’s, in its place', async () => {
    for (const answer of [0, 1]) {
      const a = app({ answers: [() => (a.q.onceAnswered(() => a.did.push('service gone, said')), a.quit(), 0), answer] })
      a.guard.report(1)
      a.close({ last: false })
      await a.settled()
      expect(a.did).toEqual(['asked', 'question closed', 'asked', ...(answer ? went : ['stayed', 'service gone, said'])])
    }
  })

  it('its page dead, there is nothing left to ask: Mail goes, and no dead page stays', async () => {
    for (const late of [false, true]) {
      const page = late ? { onFlush: () => a.guard.report(1) } : {}
      const a = app({ page })
      const loads = []
      const lives = life.createPageLife({ load: async () => void loads.push('loaded'), giveUp: () => loads.push('asked about'), leaving: () => a.q.windowGoing })
      if (!late) a.guard.report(1)
      a.quit()
      await a.settled()
      expect(a.did.at(-1)).toBe('asked')
      a.guard.gone()
      a.q.emptied()
      lives.gone({ reason: 'crashed' })
      await a.settled()
      expect(a.did.slice(a.did.indexOf('question closed'))).toEqual(['question closed', ...(late ? went.slice(2) : went)])
      expect(loads).toEqual([])
    }
  })

  it('on a Mac, what waited for the window’s answer comes once it has closed, not over it as it goes', async () => {
    const a = app({ answers: [() => (a.q.onceAnswered(() => a.did.push('service gone, said')), 1)] })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['asked', 'drafts saved', 'window closed', 'service gone, said'])
  })

  it('on a Mac, one sent before the window has closed, as it leaves full screen, is asked about', async () => {
    const a = app({ answers: [0] })
    const { asks } = a.guard
    a.guard.asks = function (leaving) {
      const asked = asks.call(this, leaving)
      // After the last look, before the window has closed.
      if (a.did.includes('drafts saved') && !asked) queueMicrotask(() => a.guard.report(1))
      return asked
    }
    a.close({ last: false })
    await a.settled()
    expect(a.did).toEqual(['drafts saved', 'asked'])
    expect(a.q.windowGoing).toBe(false)
  })

  it('its page dead after a SIGTERM that left the question open, Mail doesn’t restart into the update', async () => {
    const a = app({ page: { onFlush: () => a.guard.report(0, 1) }, stage: () => a.did.push('staged') })
    await a.restart()
    await a.settled()
    a.q.fromOutside()
    await a.settled()
    expect(a.did.at(-1)).toBe('asked')
    a.guard.gone()
    a.q.emptied()
    await a.settled()
    expect(a.did).toContain('question closed')
    expect(a.did).not.toContain('installed')
    expect(a.did.slice(-went.length + 2)).toEqual(went.slice(2))
  })

  it('on a Mac, its page dead under the window’s question, the window closes and no page is loaded for it', async () => {
    const a = app()
    const loads = []
    const lives = life.createPageLife({ load: async () => void loads.push('loaded'), giveUp: () => loads.push('asked about'), leaving: () => a.q.windowGoing })
    a.guard.report(1)
    a.close({ last: false })
    await a.settled()
    a.guard.gone()
    a.q.emptied()
    lives.gone({ reason: 'crashed' })
    await a.settled()
    expect(a.did.at(-1)).toBe('window closed')
    expect(loads).toEqual([])
  })

  it('what waited for a restart’s first answer is said once, though its second is Cancel', async () => {
    const a = app({ answers: [() => (a.q.onceAnswered(() => a.did.push('service gone, said')), 1), 0], page: { onFlush: () => a.guard.report(2) }, stage: () => a.did.push('staged') })
    a.guard.report(1)
    await a.restart()
    await a.settled()
    expect(a.did.at(-1)).toBe('stayed')
    expect(a.did.filter(d => d === 'service gone, said')).toHaveLength(1)
  })

  it('its window gone, there is nothing left to ask: Mail goes', async () => {
    const a = app()
    a.guard.report(1)
    a.quit()
    a.guard.reset()
    a.q.closed()
    await a.settled()
    expect(a.did).toEqual(['asked', 'question closed', ...went])
  })

  it('one that can’t be shown is taken for Cancel', async () => {
    const a = app()
    a.guard.ask = async () => { throw new Error('no display') }
    a.guard.report(1)
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['error', 'stayed'])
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
    await expect(a.restart()).resolves.toBe('leaving')
    await a.settled()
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
    await expect(a.restart()).resolves.toBe('leaving')
    await a.settled()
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
    await a.settled()
    a.guard.report(1)
    a.quit()
    await a.settled()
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
    /** What waits, each told apart: 'kept' (a draft too), 'nowhere' (kept nowhere else), or 'large' (a draft too large to save). */
    let waiting = []
    /** Of those, what a Quit anyway was about, while that holds. */
    let agreed = new Set()
    let asked = false // a restart, not called off since
    let mustGo = false // a SIGTERM came, and wasn't called off since
    let hidden = false
    let gone = false
    let closing = false // the window, alone, its drafts being saved
    let open = true // Mail's window; closed alone on a Mac, and opened again
    let button = 'ready'
    let questions = 0
    let restarts = 0
    const lost = () => waiting.some(one => one.kind !== 'kept')
    const dropped = outside => waiting.some(one => !agreed.has(one) && !(outside && one.kind === 'kept'))
    const guard = createOutboxGuard(({ buttons: [, how] }, signal) => new Promise(resolve => {
      if (hidden) wrong('a question on a hidden window')
      if (questions++) wrong('two questions at once')
      say(`a question, ${how}`)
      const about = [...waiting]
      const windows = !last && how === 'Close anyway'
      const answer = () => {
        questions--
        if (mustGo && !lost()) wrong('a question left open after a SIGTERM')
        const yes = random(2)
        say(yes ? 'Quit anyway' : 'Cancel')
        if (yes) for (const one of about) agreed.add(one)
        else {
          agreed.clear()
          mustGo = false
          // On a Mac a close called off is the window's alone: a restart asks again itself.
          if (!windows) asked = false
        }
        resolve(yes)
      }
      ends.push(answer)
      signal.addEventListener('abort', () => {
        questions--
        say('question closed')
        // After a SIGTERM: nobody said yes. Without one, its page gone, a restart goes on as asked for.
        if (!windows && mustGo) asked = false
        ends.splice(ends.indexOf(answer), 1, () => resolve(0)) // The dialog itself goes later.
      })
    }))
    const outbox = next => {
      waiting = next
      const count = kind => waiting.filter(one => one.kind === kind).length
      guard.report(count('kept') + count('nowhere'), count('large'), count('nowhere'))
      q.recheck()
    }
    const quit = () => {
      let prevented = false
      q.beforeQuit({ preventDefault: () => (prevented = true) })
      if (!prevented) gone = true
    }
    const q = createQuit({
      outbox: guard,
      stayed: () => {
        button = button === 'restarting' ? 'ready' : button
        agreed.clear()
      },
      saveDrafts: () => step('saving drafts'),
      hide: () => void (hidden = true),
      stopService: leaving => {
        if (!hidden) wrong('the service stops under a window in use')
        if (!q.underway) wrong('the service stops with Mail not quitting')
        // From outside, those kept are there at the next start.
        if (dropped(leaving.outside)) wrong('a message dropped without a yes')
        return step('stopping', [null, null, new Error('no')])
      },
      quit,
      notInstalled: () => void (gone = true),
      timers: { setTimeout: fn => void timers.push(fn) },
    })
    const restart = async () => {
      if (button !== 'ready') return
      button = 'restarting'
      // Pressed while something else is under way, it does nothing: nobody asked for a restart by it.
      const refused = q.asking || q.leaving || asked
      asked ||= !refused
      const mine = refused ? 0 : ++restarts
      const went = await q.restartToUpdate({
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
      if (refused && went !== 'stayed') wrong('a restart begun over something else')
      // Not coming, so nothing may be installed for it.
      if (went !== 'leaving' && mine === restarts) asked = false
      // Agreed to for a restart that isn't coming, unless for the window's close, a quit or a later restart too.
      if (went === 'failed' && mine === restarts && !q.windowGoing && !q.asking && !closing) agreed.clear()
      if (went !== 'leaving' && button === 'restarting') button = went === 'failed' ? 'stuck' : 'ready'
    }
    const close = () => {
      if (!open || gone) return
      let prevented = false
      q.beforeClose({ preventDefault: () => (prevented = true) }, { last, saveDrafts: () => ((closing = true), step('saving the window’s drafts').finally(() => (closing = false))), close: () => ends.push(close) })
      if (prevented) return
      if (dropped(q.underway && mustGo)) wrong('a message dropped with its window without a yes')
      say('window closed')
      open = false
      guard.reset()
      waiting = []
      agreed.clear()
      q.closed()
    }
    const events = {
      quit,
      SIGTERM: () => {
        mustGo = true
        q.fromOutside()
      },
      close,
      open: () => void (open = true),
      restart: () => void (hidden || !open || restart()),
      send: () => void (hidden || !open || outbox([...waiting, { kind: random(4) ? 'kept' : 'nowhere' }])),
      'a draft grows too large': () => void (hidden || !open || outbox([...waiting, { kind: 'large' }])),
      'one goes, or is saved': () => void (waiting.length && outbox(waiting.toSpliced(random(waiting.length), 1))),
      'the page dies': () => {
        guard.gone()
        waiting = []
        agreed.clear()
        q.emptied()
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
    expect([...seen]).toEqual(expect.arrayContaining(['Cancel', 'Quit anyway', 'staging: failed', 'stopping: failed', 'installing', 'window closed', 'question closed']))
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
