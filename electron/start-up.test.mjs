import { EventEmitter } from 'node:events'
import { readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import { ORIGIN, appHandler } from './app-protocol.cjs'
import { createDraftFlush } from './draft-flush.cjs'
import {
  LINUX_EDGE, PAINT_WAIT_MS, SPLASH_FADE_MS, SPLASH_PAGE, SPLASH_SIZE, askGoneOn, bringForward, toBeSeen, fadeSteps, firstRunWindow, goneQuestion, handOver, oneStart, pageStep, reopenAt, showWhenPainted, shownPage,
  splashEdge, splashOptions, splashPosition, splashUrl, startUp, watchSplash, windowBar,
} from './start-up.cjs'
import { exitedBeforeAnswer } from './service.cjs'

/* #51: a dock click showed nothing until the service answered, seconds on a large mailbox. #57: a splash of its own. */

/** A start whose service answers when the test says. */
function deferred() {
  let resolve, reject
  const promise = new Promise((res, rej) => ((resolve = res), (reject = rej)))
  return { promise, resolve, reject }
}

const tick = () => new Promise(resolve => setTimeout(resolve))

/** A BrowserWindow, as far as start-up.cjs uses one: says what was done to it, in steps (shared, to see the order). */
function fakeWindow(name, steps = [], { visible = false } = {}) {
  const win = new EventEmitter()
  win.calls = []
  let destroyed = false
  let shown = visible
  const did = call => (win.calls.push(call), steps.push(`${name} ${call}`))
  win.show = () => ((shown = true), did('show'))
  win.showInactive = () => ((shown = true), did('showInactive'))
  win.maximize = () => did('maximize')
  win.focus = () => did('focus')
  win.restore = () => did('restore')
  win.close = () => {
    did('close')
    destroyed = true
    win.emit('closed')
  }
  win.webContents = new EventEmitter()
  win.isDestroyed = () => destroyed
  win.isVisible = () => shown
  win.isMinimized = () => false
  return win
}

describe('startUp: the splash first, then the service, then Mail’s window', () => {
  it('opens the splash before the service is waited for, and Mail’s window only once it answers', async () => {
    const steps = []
    const service = deferred()
    const started = startUp({
      openSplash: () => steps.push('splash'),
      start: () => (steps.push('service starting'), service.promise),
      showPage: async () => steps.push('page'),
      showFailure: vi.fn(),
      failed: vi.fn(),
    })
    await tick()
    expect(steps).toEqual(['splash', 'service starting'])
    service.resolve()
    expect(await started).toBe(true)
    expect(steps).toEqual(['splash', 'service starting', 'page'])
  })

  it('says a failed start in the splash, with no dialog and no Mail window', async () => {
    const showFailure = vi.fn(async () => true)
    const failed = vi.fn()
    const showPage = vi.fn()
    const error = new Error('The Mail service could not start: no Java')
    expect(await startUp({ openSplash: () => true, start: async () => { throw error }, showPage, showFailure, failed })).toBe(false)
    expect(showFailure).toHaveBeenCalledWith(error)
    expect(failed).not.toHaveBeenCalled()
    expect(showPage).not.toHaveBeenCalled()
  })

  it('falls back to the dialog only when there is no splash to say it in', async () => {
    const error = new Error('no service')
    const logError = vi.fn()
    for (const openSplash of [() => false, () => { throw new Error('no display') }]) {
      const showFailure = vi.fn(async () => true)
      const failed = vi.fn()
      await startUp({ openSplash, start: async () => { throw error }, showPage: vi.fn(), showFailure, failed, logError })
      expect(showFailure).not.toHaveBeenCalled()
      expect(failed).toHaveBeenCalledWith(error)
    }
    // A splash that can't show it (closed meanwhile, an end-to-end run) or that throws: the dialog too.
    for (const showFailure of [vi.fn(async () => false), vi.fn(async () => { throw new Error('gone') })]) {
      const failed = vi.fn()
      await startUp({ openSplash: () => true, start: async () => { throw error }, showPage: vi.fn(), showFailure, failed, logError })
      expect(failed).toHaveBeenCalledWith(error)
    }
    expect(logError).toHaveBeenCalledWith('Could not open the splash:', expect.any(Error))
  })

  it('says nothing of a start cut short by quitting: closing the splash while it starts is no failure', async () => {
    const showFailure = vi.fn(async () => true)
    const failed = vi.fn()
    const showPage = vi.fn()
    const result = await startUp({
      openSplash: () => true,
      start: async () => { throw new Error('The Mail service exited (SIGTERM)') },
      showPage, showFailure, failed, quitting: () => true,
    })
    expect(result).toBe(false)
    expect(showFailure).not.toHaveBeenCalled()
    expect(failed).not.toHaveBeenCalled()
    expect(showPage).not.toHaveBeenCalled()
  })

  it('still starts the service when the splash could not be made, and shows Mail’s window after', async () => {
    const steps = []
    await startUp({
      openSplash: () => { throw new Error('no display') },
      start: async () => steps.push('service'),
      showPage: async () => steps.push('page'),
      showFailure: vi.fn(),
      failed: vi.fn(),
    })
    expect(steps).toEqual(['service', 'page'])
  })
})

describe('Try again after a failed start (#56)', () => {
  /** A run of startUp whose service the test answers or fails, on a splash that says each step. */
  function mail({ quitting = () => false } = {}) {
    const steps = []
    const services = []
    const starts = oneStart((openSplash, minMs = 0) => startUp({
      openSplash, minMs, quitting,
      start: () => {
        const service = deferred()
        services.push(service)
        steps.push('service starting')
        return service.promise
      },
      showPage: async () => steps.push('page'),
      showFailure: async error => steps.push(`failed: ${error.message}`),
      failed: error => steps.push(`dialog: ${error.message}`),
    }))
    return { steps, services, starts, splash: () => steps.push('splash starting') }
  }

  it('starts the service again in the same splash, says a second failure’s own reason, then opens Mail’s window once', async () => {
    const { steps, services, starts, splash } = mail()
    const first = starts.begin(splash)
    services[0].reject(new Error('no Java'))
    expect(await first).toBe(false)
    const second = starts.again(splash)
    await tick()
    services[1].reject(new Error('database held'))
    await second
    const third = starts.again(splash)
    await tick()
    services[2].resolve()
    expect(await third).toBe(true)
    expect(steps).toEqual([
      'splash starting', 'service starting', 'failed: no Java',
      'splash starting', 'service starting', 'failed: database held',
      'splash starting', 'service starting', 'page',
    ])
  })

  it('never starts two services: pressed twice it starts once, and not before one still going has ended', async () => {
    const { steps, services, starts, splash } = mail()
    const first = starts.begin(splash)
    expect(starts.begin(splash)).toBe(first)
    const pressed = [starts.again(splash), starts.again(splash)]
    await tick()
    expect(services).toHaveLength(1)
    services[0].reject(new Error('stopped'))
    await first
    await tick()
    expect(services).toHaveLength(2)
    services[1].resolve()
    await Promise.all(pressed)
    expect(services).toHaveLength(2)
    expect(steps.filter(step => step === 'page')).toHaveLength(1)
  })

  it('says a failure at once only the first time: tried again, the splash says it is starting for a moment first', async () => {
    vi.useFakeTimers()
    try {
      const { steps, services, starts, splash } = mail()
      const again = starts.begin(splash, 600)
      services[0].reject(new Error('not built'))
      await vi.advanceTimersByTimeAsync(599)
      expect(steps.at(-1)).toBe('service starting')
      await vi.advanceTimersByTimeAsync(1)
      await again
      expect(steps.at(-1)).toBe('failed: not built')
    } finally {
      vi.useRealTimers()
    }
  })

  it('says nothing when Mail quits during that moment', async () => {
    let quit = false
    const { steps, services, starts, splash } = mail({ quitting: () => quit })
    const again = starts.begin(splash, 20)
    services[0].reject(new Error('not built'))
    await tick()
    quit = true
    expect(await again).toBe(false)
    expect(steps).toEqual(['splash starting', 'service starting'])
  })
})

describe('goneQuestion: the service stopped while Mail is open', () => {
  it('says how it stopped, then, when starting it again failed, why, with Start again still there to press', () => {
    const buttons = ['Start again', 'Quit']
    expect(goneQuestion({ code: null, signal: 'SIGKILL', log: '/tmp/mail.log' }))
      .toMatchObject({ message: 'The Mail service stopped', detail: 'It exited (SIGKILL) while Mail was open. The log is at /tmp/mail.log.', buttons })
    const error = new Error(exitedBeforeAnswer({ code: 1, signal: null, port: 6000, output: '[SQLITE_BUSY] The database file is locked\n\tat Main' }))
    expect(goneQuestion({ code: null, signal: 'SIGKILL', error, log: '/tmp/mail.log' })).toMatchObject({
      message: 'Mail could not start its service',
      detail: 'Another program is using Mail’s database. Close it, then try again.\nThe Mail service exited (code 1) before it answered on port 6000.\n\nThe log is at /tmp/mail.log.',
      buttons,
    })
  })
})

describe('firstRunWindow: Mail’s window small and centred while first run shows, then filling the screen (#507)', () => {
  const large = { x: 100, y: 40, width: 1920, height: 1040 }
  const usual = { width: 1280, height: 820 }
  const small = { x: 680, y: 92, width: 760, height: 936 }
  function made({ shown = false, background = false, area = large } = {}) {
    const win = fakeWindow('main')
    const at = { shown, maximized: false }
    win.isMaximized = () => at.maximized
    win.isFullScreen = () => false
    win.setBounds = b => win.calls.push(b)
    return { win, at, first: firstRunWindow(win, { area: () => area, usual, shown: () => at.shown, background }) }
  }

  it('told before it shows, it shows so, not maximized; told it is over, it fills the screen, its usual size under that', () => {
    const { win, at, first } = made()
    first.told(true)
    first.told(true)
    handOver(win, { closeSplash: () => {}, maximize: () => !first.small })
    win.emit('ready-to-show')
    expect(win.calls).toEqual([small, 'show'])
    at.shown = true
    win.calls.length = 0
    first.told(false)
    first.told(false)
    expect(win.calls).toEqual([{ x: 420, y: 150, ...usual }, 'maximize'])
  })

  it('is as high as what it asks, with nothing to scroll to, where the screen has room', () => {
    const { win, first } = made({ area: { x: 0, y: 0, width: 2560, height: 1400 } })
    first.told(true)
    expect(win.calls).toEqual([{ x: 900, y: 204, width: 760, height: 992 }])
  })

  it('is never as high as a low screen, nor its usual size larger than one', () => {
    const { win, at, first } = made({ area: { x: 0, y: 30, width: 1200, height: 690 } })
    first.told(true)
    at.shown = true
    first.told(false)
    expect(win.calls).toEqual([{ x: 220, y: 65, width: 760, height: 621 }, { x: 0, y: 30, width: 1200, height: 690 }, 'maximize'])
  })

  it('is as at any start when first run was seen, and one already shown is never made small', () => {
    const { win, first } = made()
    first.told(false)
    expect(win.calls).toEqual([])
    const open = made({ shown: true })
    open.first.told(true)
    expect(open.win.calls).toEqual([])
    expect(open.first.small).toBe(false)
  })

  it('is left as it is if the person had it fill the screen already, and doesn’t fill it for a test in the background', () => {
    const filled = made()
    filled.first.told(true)
    Object.assign(filled.at, { shown: true, maximized: true })
    filled.first.told(false)
    expect(filled.win.calls).toEqual([small])
    const behind = made({ background: true })
    behind.first.told(true)
    behind.at.shown = true
    behind.first.told(false)
    expect(behind.win.calls).not.toContain('maximize')
  })
})

describe('handOver: Mail’s window, made hidden, shown once its page has painted, then the splash closed', () => {
  it('never shows an empty main window, shows it maximized when painted, and only then closes the splash', async () => {
    const steps = []
    const quit = vi.fn()
    const splash = watchSplash(fakeWindow('splash', steps, { visible: true }), { quit })
    const main = fakeWindow('main', steps)
    const shown = vi.fn()
    handOver(main, { closeSplash: () => splash.close(), shown })
    // Made with show: false, Mail's page loading: nothing shown, the splash still up.
    expect(steps).toEqual([])
    main.emit('ready-to-show')
    await tick()
    expect(steps).toEqual(['main maximize', 'main show', 'splash close'])
    expect(shown).toHaveBeenCalledTimes(1)
    // Closed by the hand-over, the splash doesn't quit Mail.
    expect(quit).not.toHaveBeenCalled()
  })

  it('fades the splash out before closing it, and closes it even if the fade fails', async () => {
    const steps = []
    const fade = vi.fn(async () => steps.push('fade'))
    const splash = watchSplash(fakeWindow('splash', steps, { visible: true }), { quit: vi.fn(), fade })
    await splash.close()
    expect(steps).toEqual(['fade', 'splash close'])
    // Once: a second close does nothing more.
    await splash.close()
    expect(fade).toHaveBeenCalledTimes(1)

    const logError = vi.fn()
    const broken = watchSplash(fakeWindow('other', steps, { visible: true }), { quit: vi.fn(), fade: async () => { throw new Error('gone') }, logError })
    await broken.close()
    expect(steps.at(-1)).toBe('other close')
    expect(logError).toHaveBeenCalledWith('Could not fade the splash out:', expect.any(Error))
  })

  it('fades in about a frame’s steps, down to clear', () => {
    expect(SPLASH_FADE_MS).toBe(150)
    const steps = fadeSteps(SPLASH_FADE_MS)
    expect(steps.length).toBeGreaterThanOrEqual(8)
    expect(steps.at(-1)).toBe(0)
    expect(steps.every((step, i) => i === 0 || step < steps[i - 1])).toBe(true)
  })

  it('says so when Mail’s page stops before it painted, instead of the splash spinning on over a hidden window', () => {
    const steps = []
    const main = fakeWindow('main', steps)
    const stopped = vi.fn()
    handOver(main, { closeSplash: () => steps.push('splash close'), stopped })
    main.webContents.emit('render-process-gone', {}, { reason: 'crashed' })
    expect(stopped).toHaveBeenCalledWith({ reason: 'crashed' })
    // Neither shown nor the splash closed: the failure is said in it.
    main.emit('ready-to-show')
    expect(steps).toEqual([])
  })

  it('shows Mail’s window anyway when its page hasn’t painted in time, never a splash forever', () => {
    vi.useFakeTimers()
    try {
      const steps = []
      const main = fakeWindow('main', steps)
      const late = vi.fn()
      handOver(main, { closeSplash: () => steps.push('splash close'), late })
      vi.advanceTimersByTime(PAINT_WAIT_MS - 1)
      expect(steps).toEqual([])
      vi.advanceTimersByTime(1)
      expect(steps).toEqual(['main maximize', 'main show', 'splash close'])
      expect(late).toHaveBeenCalledTimes(1)
      // Painted after all: nothing more.
      main.emit('ready-to-show')
      expect(steps).toHaveLength(3)
    } finally {
      vi.useRealTimers()
    }
  })

  it('says Mail’s window has shown, and still so once minimized or hidden (Cmd+H), when isVisible is false again', () => {
    const main = fakeWindow('main')
    const handed = handOver(main, { closeSplash: () => {}, shown: () => expect(handed.shown).toBe(true) })
    expect(handed.shown).toBe(false)
    main.emit('ready-to-show')
    expect(handed.shown).toBe(true)
    main.isVisible = () => false
    expect(handed.shown).toBe(true)
  })

  it('never says a window whose page stopped before it painted has shown', () => {
    const main = fakeWindow('main')
    const handed = handOver(main, { closeSplash: () => {} })
    main.webContents.emit('render-process-gone', {}, { reason: 'crashed' })
    main.emit('ready-to-show')
    expect(handed.shown).toBe(false)
  })

  it('keeps a test’s windows in the background (MAIL_TEST_WINDOWS=background), off the person’s focus', () => {
    const steps = []
    const main = fakeWindow('main', steps)
    handOver(main, { closeSplash: () => {}, background: true })
    main.emit('ready-to-show')
    expect(steps).toEqual(['main showInactive'])
  })
})

describe('watchSplash: closing the splash quits', () => {
  it('quits when the person closes it while Mail starts or after a failed start (Ctrl+Q, Alt+F4, Quit)', () => {
    const quit = vi.fn()
    const win = fakeWindow('splash', [], { visible: true })
    watchSplash(win, { quit })
    win.close()
    expect(quit).toHaveBeenCalledTimes(1)
  })
})

describe('the splash’s window', () => {
  it('is in the middle of the work area on a Mac, whose own centring is well above it; elsewhere as centred', () => {
    // The Dock at the right, then a screen whose work area starts away from the corner.
    expect(splashPosition('darwin', { width: 640, height: 400 }, { x: 0, y: 29, width: 1307, height: 849 })).toEqual({ x: 334, y: 254 })
    expect(splashPosition('darwin', { width: 640, height: 400 }, { x: 60, y: 25, width: 1440, height: 875 })).toEqual({ x: 460, y: 263 })
    for (const platform of ['linux', 'win32']) expect(splashPosition(platform, { width: 640, height: 400 }, { x: 0, y: 0, width: 1920, height: 1080 })).toEqual({})
  })

  it('is 640×400, frameless, centred, not resizable, shown only once painted, on every platform', () => {
    for (const [platform, env] of [['linux', { WAYLAND_DISPLAY: 'wayland-0' }], ['linux', {}], ['darwin', {}], ['win32', {}]]) {
      const options = splashOptions(platform, env)
      expect(options).toMatchObject({ frame: false, center: true, resizable: false, maximizable: false, fullscreenable: false, show: false, useContentSize: true })
      const edge = splashEdge(platform, env)
      expect([options.width - 2 * edge, options.height - 2 * edge]).toEqual([SPLASH_SIZE.width, SPLASH_SIZE.height])
      expect(SPLASH_SIZE).toEqual({ width: 640, height: 400 })
    }
  })

  it('is transparent on Linux, the page drawing its corners and shadow inside the edge; the system’s elsewhere', () => {
    expect(splashOptions('linux', { WAYLAND_DISPLAY: 'wayland-0' })).toMatchObject({ transparent: true, backgroundColor: '#00000000', hasShadow: false, width: 640 + 2 * LINUX_EDGE })
    for (const platform of ['darwin', 'win32']) {
      expect(splashOptions(platform).transparent).toBeUndefined()
      expect(splashOptions(platform).hasShadow).toBe(true)
      expect(splashEdge(platform)).toBe(0)
    }
  })

  it('is see-through on Linux only where a compositor runs: Wayland, or X11 on a desktop known to have one (#61)', () => {
    for (const env of [
      { WAYLAND_DISPLAY: 'wayland-0' }, { WAYLAND_DISPLAY: 'wayland-1', XDG_CURRENT_DESKTOP: 'sway' },
      ...['GNOME', 'ubuntu:GNOME', 'KDE', 'X-Cinnamon', 'Budgie:GNOME', 'Pantheon'].map(name => ({ XDG_CURRENT_DESKTOP: name })),
    ]) expect([env, splashEdge('linux', env), splashOptions('linux', env).transparent]).toEqual([env, LINUX_EDGE, true])
    for (const env of [{}, { WAYLAND_DISPLAY: '' }, { XDG_CURRENT_DESKTOP: '' }, ...['i3', 'XFCE', 'LXQt', 'MATE', 'GNOME-Flashback:GNOME'].map(name => ({ XDG_CURRENT_DESKTOP: name }))]) {
      expect([env, splashEdge('linux', env)]).toEqual([env, 0])
      const options = splashOptions('linux', env)
      expect([options.transparent, options.backgroundColor, options.hasShadow, options.width, options.height]).toEqual([undefined, undefined, true, 640, 400])
    }
    // Nothing of the session's matters elsewhere.
    for (const platform of ['darwin', 'win32']) expect(splashEdge(platform, { WAYLAND_DISPLAY: 'wayland-0', XDG_CURRENT_DESKTOP: 'GNOME' })).toBe(0)
  })

  it('has no taskbar entry on Windows, but keeps it on Linux, where GNOME counts only such windows as the app’s', () => {
    expect(splashOptions('win32').skipTaskbar).toBe(true)
    expect(splashOptions('linux').skipTaskbar).toBe(false)
  })

  it('shows once painted, in front but not maximized', () => {
    const win = fakeWindow('splash')
    const shown = vi.fn()
    showWhenPainted(win, { maximize: false, shown })
    expect(win.calls).toEqual([])
    win.emit('ready-to-show')
    expect(win.calls).toEqual(['show'])
    expect(shown).toHaveBeenCalledTimes(1)
    // Once: a failure loaded into it later doesn't show it again.
    win.emit('ready-to-show')
    expect(win.calls).toEqual(['show'])
  })
})

describe('reopenAt: the dock (activate, a Mac) with no window open', () => {
  it('reopens on the splash before the service has started (none built: nothing yet)', () => {
    expect(reopenAt({ windows: 0, started: false, splash: true })).toBe('splash')
    expect(reopenAt({ windows: 0, started: false, splash: false })).toBe(null)
  })
  it('reopens Mail’s window once started, and never over a window still open', () => {
    expect(reopenAt({ windows: 0, started: true, splash: true })).toBe('page')
    expect(reopenAt({ windows: 1, started: true, splash: true })).toBe(null)
    expect(reopenAt({ windows: 1, started: false, splash: true })).toBe(null)
  })
  it('reopens on the splash after the service stopped with the window closed, never on a page that waits for it', () => {
    // Mail's page, started earlier, would show a dead service; the splash then asks to start it again (serviceGone).
    expect(reopenAt({ windows: 0, started: true, stopped: true, splash: true })).toBe('splash')
    expect(reopenAt({ windows: 0, started: true, stopped: true, splash: false })).toBe('page')
    expect(reopenAt({ windows: 1, started: true, stopped: true, splash: true })).toBe(null)
  })
})

describe('shownPage: Mail’s window once it has shown', () => {
  it('is Mail’s window once shown, minimized or hidden too (isVisible false); null while hidden, painting, or closed', () => {
    const main = fakeWindow('main')
    expect(shownPage(main, true)).toBe(main)
    expect(shownPage(main, false)).toBe(null)
    expect(shownPage(null, true)).toBe(null)
    main.close()
    expect(shownPage(main, true)).toBe(null)
  })
  it('gives quitting no page to flush drafts to while Mail’s window has never shown: it answers at once, not after waiting', async () => {
    const send = vi.fn()
    const main = fakeWindow('main')
    main.webContents.send = send
    main.webContents.isDestroyed = () => false
    const draftFlush = createDraftFlush({ timeoutMs: 60_000 })
    const handed = handOver(main, { closeSplash: vi.fn(), waitMs: 60_000 })
    await expect(draftFlush.flush(shownPage(main, handed.shown)?.webContents)).resolves.toEqual({ answered: false, unsaved: [], saved: 0 })
    expect(send).not.toHaveBeenCalled()
    main.emit('ready-to-show')
    expect(shownPage(main, handed.shown)).toBe(main)
    const flushed = draftFlush.flush(shownPage(main, handed.shown)?.webContents)
    expect(send).toHaveBeenCalledWith('mail:flush-drafts', 1)
    draftFlush.done(1, [], 0)
    await expect(flushed).resolves.toEqual({ answered: true, unsaved: [], saved: 0 })
  })
})

describe('toBeSeen: before a question on Mail’s window', () => {
  const window = (minimized, visible) => ({ did: [], isMinimized: () => minimized, isVisible: () => visible, restore() { this.did.push('restored'); visible = true }, show() { this.did.push('shown') } })
  it('leaves one that can be seen as it is, restores a minimized one, and shows a hidden one, a Mac’s app too', () => {
    const app = { show: vi.fn() }
    const [seen, small, hidden, linux] = [window(false, true), window(true, false), window(false, false), window(false, false)]
    toBeSeen(seen, app)
    toBeSeen(small, app)
    expect(app.show).not.toHaveBeenCalled()
    toBeSeen(hidden, app)
    expect(app.show).toHaveBeenCalledTimes(1)
    toBeSeen(linux, {})
    expect([seen, small, hidden, linux].map(w => w.did)).toEqual([[], ['restored'], ['shown'], ['shown']])
  })
})

describe('bringForward: a second launch', () => {
  it('brings the splash forward while Mail’s window is still hidden, painting, never showing that early', () => {
    const reopen = vi.fn()
    const main = fakeWindow('main')
    const splash = fakeWindow('splash', [], { visible: true })
    bringForward({ page: main, shown: false, splash }, reopen)
    expect(splash.calls).toEqual(['focus'])
    expect(main.calls).toEqual([])
    expect(reopen).not.toHaveBeenCalled()
  })
  it('brings Mail’s window forward once shown, restored if minimized (isVisible false), over a splash still fading', () => {
    const main = fakeWindow('main')
    main.isMinimized = () => true
    const splash = fakeWindow('splash', [], { visible: true })
    bringForward({ page: main, shown: true, splash }, vi.fn())
    expect(main.calls).toEqual(['restore', 'focus'])
    expect(splash.calls).toEqual([])
  })
  it('recovers the page of Mail’s window, not only focuses it; the splash, or no window, has none', () => {
    const recover = vi.fn()
    const main = fakeWindow('main')
    bringForward({ page: main, shown: true, splash: null }, vi.fn(), recover)
    expect(main.calls).toEqual(['focus'])
    expect(recover).toHaveBeenCalledOnce()
    bringForward({ page: main, shown: false, splash: fakeWindow('splash') }, vi.fn(), recover)
    bringForward({ page: null, splash: null }, vi.fn(), recover)
    expect(recover).toHaveBeenCalledOnce()
  })
  it('with no window (a Mac, Mail’s window closed), reopens as the dock does; nor shows a hidden one with no splash', () => {
    const reopen = vi.fn()
    bringForward({ page: null, splash: null }, reopen)
    const gone = fakeWindow('gone')
    gone.close()
    bringForward({ page: gone, shown: true, splash: gone }, reopen)
    const hidden = fakeWindow('main')
    bringForward({ page: hidden, shown: false, splash: null }, reopen)
    expect(hidden.calls).toEqual([])
    expect(reopen).toHaveBeenCalledTimes(3)
  })
})

describe('askGoneOn: the service stopped while Mail runs', () => {
  it('asks on Mail’s window once shown, which then reloads', () => {
    const main = fakeWindow('main', [], { visible: true })
    const splash = fakeWindow('splash', [], { visible: true }) // fading out
    expect(askGoneOn({ page: main, shown: true, splash })).toEqual({ parent: main, drop: null, onSplash: false })
    expect(askGoneOn({ page: main, shown: true, splash: null })).toEqual({ parent: main, drop: null, onSplash: false })
  })
  it('keeps Mail’s window once shown though minimized or hidden (isVisible false), the dialog then on no window', () => {
    const main = fakeWindow('main')
    const splash = fakeWindow('splash', [], { visible: true }) // fading out
    expect(askGoneOn({ page: main, shown: true, splash })).toEqual({ parent: null, drop: null, onSplash: false })
  })
  it('asks on the splash, never on Mail’s window still hidden, painting, which is dropped and follows as at launch', () => {
    const main = fakeWindow('main')
    const splash = fakeWindow('splash', [], { visible: true })
    expect(askGoneOn({ page: main, shown: false, splash })).toEqual({ parent: splash, drop: main, onSplash: true })
    expect(askGoneOn({ page: null, splash })).toEqual({ parent: splash, drop: null, onSplash: true })
  })
  it('parents the dialog to no window rather than one not shown, so it is seen', () => {
    const main = fakeWindow('main')
    expect(askGoneOn({ page: main, shown: false, splash: null })).toEqual({ parent: null, drop: null, onSplash: false })
    const splash = fakeWindow('splash')
    expect(askGoneOn({ page: null, splash })).toEqual({ parent: null, drop: null, onSplash: true })
  })
  it('asks nothing with no window open (a Mac, Mail’s window closed): asked when one reopens', () => {
    const gone = fakeWindow('gone')
    gone.close()
    expect(askGoneOn({ page: null, splash: undefined })).toBe(null)
    expect(askGoneOn({ page: gone, shown: true, splash: gone })).toBe(null)
  })
})

describe('pageStep: Mail’s window once the service has answered', () => {
  it('creates it, or once shown (minimized or hidden too) focuses it and closes the splash', () => {
    expect(pageStep({ page: null, answering: true })).toBe('create')
    const gone = fakeWindow('gone')
    gone.close()
    expect(pageStep({ page: gone, shown: true, answering: true })).toBe('create')
    expect(pageStep({ page: fakeWindow('main', [], { visible: true }), shown: true, answering: true })).toBe('focus')
    expect(pageStep({ page: fakeWindow('main'), shown: true, answering: true })).toBe('focus')
  })
  it('never closes the splash over Mail’s window still hidden, painting: handOver does once it shows', () => {
    expect(pageStep({ page: fakeWindow('main'), shown: false, answering: true })).toBe('painting')
  })
  it('opens nothing on a service that stopped since it answered: the splash asks, and opens it after', () => {
    expect(pageStep({ page: null, answering: false })).toBe(null)
    expect(pageStep({ page: fakeWindow('main', [], { visible: true }), shown: true, answering: false })).toBe(null)
  })
})

describe('the splash’s page', () => {
  it('is the built UI’s start.html on the app’s own origin: starting, or failed with the log’s path, and its edge', () => {
    expect(splashUrl()).toBe(`${ORIGIN}/${SPLASH_PAGE}`)
    const failed = new URL(splashUrl({ error: 'The Mail service exited (code 1) & said "no"', log: '/tmp/liberation-mail-me.log' }, { edge: LINUX_EDGE }))
    expect(failed.origin === 'null' ? `${failed.protocol}//${failed.host}` : failed.origin).toBe(ORIGIN)
    expect(failed.pathname).toBe(`/${SPLASH_PAGE}`)
    expect(failed.searchParams.get('error')).toBe('The Mail service exited (code 1) & said "no"')
    expect(failed.searchParams.get('log')).toBe('/tmp/liberation-mail-me.log')
    expect(failed.searchParams.get('edge')).toBe(String(LINUX_EDGE))
  })

  it('is built beside Mail’s page and served as it is, with the same policy', async () => {
    const vite = readFileSync(new URL('../vite.config.ts', import.meta.url), 'utf8')
    expect(vite).toMatch(/start: 'start\.html'/)
    const root = new URL('..', import.meta.url).pathname
    const handle = appHandler({ root, service: () => null })
    const res = await handle(new Request(splashUrl({ error: 'x' })))
    expect(res.status).toBe(200)
    expect(res.headers.get('content-security-policy')).toContain("default-src 'self'")
    expect(await res.text()).toContain('/src/start.tsx')
  })
})

describe('the top of Mail’s window (windowBar)', () => {
  it('is the page’s on Linux, shares the first row with a Mac’s own controls, and is the system’s on Windows', () => {
    expect(windowBar('linux')).toEqual({ titleBarStyle: 'hidden' })
    expect(windowBar('darwin')).toMatchObject({ titleBarStyle: 'hiddenInset' })
    expect(windowBar('win32')).toEqual({})
  })
})
