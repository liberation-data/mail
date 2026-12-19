import { EventEmitter } from 'node:events'
import { readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { ORIGIN, appHandler } from './app-protocol.cjs'
import { START_PAGE, bringForward, reopenAt, showWhenPainted, startPageUrl, startUp } from './start-up.cjs'

/* #51: a dock click showed nothing until the service answered, seconds on a large mailbox. */

/** A start whose service answers when the test says. */
function deferred() {
  let resolve, reject
  const promise = new Promise((res, rej) => ((resolve = res), (reject = rej)))
  return { promise, resolve, reject }
}

const tick = () => new Promise(resolve => setTimeout(resolve))

describe('startUp: the window first, then the service, then Mail’s page', () => {
  it('opens the window before the service is waited for, and loads Mail’s page only once it answers', async () => {
    const steps = []
    const service = deferred()
    const started = startUp({
      openWindow: () => steps.push('window'),
      start: () => (steps.push('service starting'), service.promise),
      showPage: async () => steps.push('page'),
      showFailure: vi.fn(),
      failed: vi.fn(),
    })
    await tick()
    expect(steps).toEqual(['window', 'service starting'])
    service.resolve()
    expect(await started).toBe(true)
    expect(steps).toEqual(['window', 'service starting', 'page'])
  })

  it('says a failed start in the window, with no dialog', async () => {
    const showFailure = vi.fn(async () => true)
    const failed = vi.fn()
    const showPage = vi.fn()
    const error = new Error('The Mail service could not start: no Java')
    expect(await startUp({ openWindow: () => true, start: async () => { throw error }, showPage, showFailure, failed })).toBe(false)
    expect(showFailure).toHaveBeenCalledWith(error)
    expect(failed).not.toHaveBeenCalled()
    expect(showPage).not.toHaveBeenCalled()
  })

  it('falls back to the dialog only when there is no window to say it in', async () => {
    const error = new Error('no service')
    const logError = vi.fn()
    for (const openWindow of [() => false, () => { throw new Error('no display') }]) {
      const showFailure = vi.fn(async () => true)
      const failed = vi.fn()
      await startUp({ openWindow, start: async () => { throw error }, showPage: vi.fn(), showFailure, failed, logError })
      expect(showFailure).not.toHaveBeenCalled()
      expect(failed).toHaveBeenCalledWith(error)
    }
    // A window that can't show it (closed meanwhile, an end-to-end run) or that throws: the dialog too.
    for (const showFailure of [vi.fn(async () => false), vi.fn(async () => { throw new Error('gone') })]) {
      const failed = vi.fn()
      await startUp({ openWindow: () => true, start: async () => { throw error }, showPage: vi.fn(), showFailure, failed, logError })
      expect(failed).toHaveBeenCalledWith(error)
    }
    expect(logError).toHaveBeenCalledWith('Could not open the window:', expect.any(Error))
  })

  it('says nothing of a start cut short by quitting: closing the window while it starts is no failure', async () => {
    const showFailure = vi.fn(async () => true)
    const failed = vi.fn()
    const showPage = vi.fn()
    const result = await startUp({
      openWindow: () => true,
      start: async () => { throw new Error('The Mail service exited (SIGTERM)') },
      showPage, showFailure, failed, quitting: () => true,
    })
    expect(result).toBe(false)
    expect(showFailure).not.toHaveBeenCalled()
    expect(failed).not.toHaveBeenCalled()
    expect(showPage).not.toHaveBeenCalled()
  })

  it('still starts the service when the window could not be made, and shows the page after', async () => {
    const steps = []
    await startUp({
      openWindow: () => { throw new Error('no display') },
      start: async () => steps.push('service'),
      showPage: async () => steps.push('page'),
      showFailure: vi.fn(),
      failed: vi.fn(),
    })
    expect(steps).toEqual(['service', 'page'])
  })
})

describe('reopenAt: the dock (activate, a Mac) with no window open', () => {
  const page = `${ORIGIN}/`
  it('reopens on the start page while the service starts, so a dock click is answered then too', () => {
    expect(reopenAt({ windows: 0, started: false, startPage: true, page })).toBe(startPageUrl())
  })
  it('reopens on Mail’s page once started, and never over a window still open', () => {
    expect(reopenAt({ windows: 0, started: true, startPage: true, page })).toBe(page)
    expect(reopenAt({ windows: 1, started: true, startPage: true, page })).toBe(null)
    expect(reopenAt({ windows: 1, started: false, startPage: true, page })).toBe(null)
  })
  it('waits for Mail’s page with no start page built', () => {
    expect(reopenAt({ windows: 0, started: false, startPage: false, page })).toBe(null)
  })
  it('reopens on the start page after the service stopped with the window closed, never on a page that waits for it', () => {
    // Mail's page, started earlier, would show a dead service; the start page then asks to start it again (serviceGone).
    expect(reopenAt({ windows: 0, started: true, stopped: true, startPage: true, page })).toBe(startPageUrl())
    expect(reopenAt({ windows: 0, started: true, stopped: true, startPage: false, page })).toBe(page)
    expect(reopenAt({ windows: 1, started: true, stopped: true, startPage: true, page })).toBe(null)
  })
})

describe('bringForward: a second launch', () => {
  const win = (minimized = false) => {
    const calls = []
    return { calls, isDestroyed: () => false, isMinimized: () => minimized, restore: () => calls.push('restore'), focus: () => calls.push('focus') }
  }
  it('brings the window forward, restored if minimized, and opens nothing more', () => {
    const reopen = vi.fn()
    const open = win(true)
    bringForward(open, reopen)
    expect(open.calls).toEqual(['restore', 'focus'])
    expect(reopen).not.toHaveBeenCalled()
  })
  it('with the window closed (a Mac), reopens it as the dock does', () => {
    const reopen = vi.fn()
    bringForward(undefined, reopen)
    bringForward({ ...win(), isDestroyed: () => true }, reopen)
    expect(reopen).toHaveBeenCalledTimes(2)
  })
})

/** A BrowserWindow, as far as showWhenPainted uses one. */
function fakeWindow() {
  const win = new EventEmitter()
  win.calls = []
  for (const name of ['show', 'showInactive', 'maximize']) win[name] = () => win.calls.push(name)
  win.isDestroyed = () => false
  return win
}

describe('showWhenPainted', () => {
  it('shows the window, maximized and in front, once its page has painted, never before', () => {
    const win = fakeWindow()
    const shown = vi.fn()
    showWhenPainted(win, { shown })
    expect(win.calls).toEqual([])
    win.emit('ready-to-show')
    expect(win.calls).toEqual(['maximize', 'show'])
    expect(shown).toHaveBeenCalledTimes(1)
    // Once: Mail's page following in the same window doesn't show it again.
    win.emit('ready-to-show')
    expect(win.calls).toEqual(['maximize', 'show'])
  })

  it('keeps a test’s window in the background (MAIL_TEST_WINDOWS=background), off the person’s focus', () => {
    const win = fakeWindow()
    showWhenPainted(win, { background: true })
    win.emit('ready-to-show')
    expect(win.calls).toEqual(['showInactive'])
  })
})

describe('the start page', () => {
  it('is the built UI’s start.html on the app’s own origin, starting or failed with the log’s path', () => {
    expect(startPageUrl()).toBe(`${ORIGIN}/${START_PAGE}`)
    const failed = new URL(startPageUrl({ error: 'The Mail service exited (code 1) & said "no"', log: '/tmp/liberation-mail-me.log' }))
    expect(failed.origin === 'null' ? `${failed.protocol}//${failed.host}` : failed.origin).toBe(ORIGIN)
    expect(failed.pathname).toBe(`/${START_PAGE}`)
    expect(failed.searchParams.get('error')).toBe('The Mail service exited (code 1) & said "no"')
    expect(failed.searchParams.get('log')).toBe('/tmp/liberation-mail-me.log')
  })

  it('is built beside Mail’s page and served as it is, with the same policy', async () => {
    const vite = readFileSync(new URL('../vite.config.ts', import.meta.url), 'utf8')
    expect(vite).toMatch(/start: 'start\.html'/)
    const root = new URL('..', import.meta.url).pathname
    const handle = appHandler({ root, service: () => null })
    const res = await handle(new Request(startPageUrl({ error: 'x' })))
    expect(res.status).toBe(200)
    expect(res.headers.get('content-security-policy')).toContain("default-src 'self'")
    expect(await res.text()).toContain('/src/start.tsx')
  })
})
