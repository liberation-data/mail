import { describe, expect, it } from 'vitest'
import guarding from './outbox-guard.cjs'
import flushing from './draft-flush.cjs'
import quitting from './quit.cjs'
const { createOutboxGuard } = guarding
const { createDraftFlush } = flushing
const { createQuit, restartToUpdate } = quitting

/** The app, as far as quitting goes: Mail's own guard and flush, a service, and a made-up updater. */
function app({ answers = [], page = {}, stage = async () => {}, install = () => {} } = {}) {
  const did = []
  const timers = []
  const guard = createOutboxGuard(() => {
    did.push('asked')
    return answers.shift()
  })
  const flush = createDraftFlush({ timeoutMs: 50 })
  const web = {
    isDestroyed: () => false,
    send: (_, id) => {
      did.push('drafts saved')
      page.onFlush?.()
      queueMicrotask(() => flush.done(id, []))
    },
  }
  const step = name => () => void did.push(name)
  const q = createQuit({
    mayLeave: () => guard.mayLeave('quit'),
    leaving: step('leaving'),
    stayed: step('stayed'),
    saveDrafts: () => flush.flush(web),
    hide: step('hidden'),
    stopService: async () => {
      await page.stopping?.()
      did.push('service stopped')
    },
    stopped: step('stopped'),
    quit: () => quit(),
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
    restartToUpdate({
      mayLeave: () => guard.mayLeave('quit'),
      stay: () => guard.stay(),
      stage: async () => {
        did.push('staged')
        await stage()
      },
      quitting: q,
      install: () => {
        did.push('installed')
        install()
        quit()
      },
      logError: () => did.push('error'),
    })
  return { did, q, guard, quit, restart, timers, settled: () => new Promise(resolve => setTimeout(resolve, 10)) }
}

describe('quitting', () => {
  it('saves the drafts, then stops the service, then goes, and installs nothing', async () => {
    const a = app()
    a.quit()
    await a.settled()
    expect(a.did).toEqual(['leaving', 'drafts saved', 'service stopped', 'stopped', 'gone'])
    expect(a.timers).toEqual([])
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
    expect(a.did.slice(4)).toEqual(['leaving', 'drafts saved', 'service stopped', 'stopped', 'gone'])
  })

  it('asked twice, goes once', async () => {
    const a = app()
    a.quit()
    a.quit()
    await a.settled()
    expect(a.did.filter(d => d === 'leaving' || d === 'gone')).toEqual(['leaving', 'gone'])
  })

  it('goes even when a step fails', async () => {
    const a = app({ page: { stopping: async () => { throw new Error('no') } } })
    a.quit()
    await a.settled()
    expect(a.did.slice(-3)).toEqual(['error', 'stopped', 'gone'])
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
    expect(b.timers).toHaveLength(1)
    b.timers[0][0]()
    expect(b.did.at(-1)).toBe('not installed')
  })
})
