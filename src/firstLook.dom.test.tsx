// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'

/* First run's one look at what Mail does by default (#496), in the whole app against a made-up service. */

const KEY = 'mail.firstLook'
const TITLE = 'What Mail does by default'

describe('the first look at what Mail does by default', () => {
  let accounts: { id: string; email: string; name: null; state: string; provider: string }[]
  let puts: { url: string; body: unknown }[]
  let answered: Promise<void>
  /** How each change of a setting is answered, in turn: at once and well, unless it says. */
  let changes: Promise<Response>[]
  /** Whether Gravatar may be asked, as the service has it; undefined: one from before there was the setting. */
  let pictureServices: boolean | undefined
  /** Whether long conversations are summarised, as the service has it; undefined: one from before there was the setting. */
  let summaries: boolean | undefined
  /** What Fornax4j says of the model for summaries on this computer; undefined: a service from before it was asked. */
  let canRun: object | undefined
  /** Its answers before that one, in turn. */
  let canRunFirst: (Response | Promise<Response>)[]
  /** What it found of Fornax4j, for Settings; undefined: nothing. */
  let models: object | undefined
  /** How often it was asked whether this computer can run the model. */
  let asked: number
  /** Whether anyone has set the switch for summaries. */
  let summariesSet: boolean
  /** The models it was asked to download. */
  let downloads: string[]
  /** Whether this computer's contacts are read, as the service has it. */
  let contactsOn = true
  const gmail = { id: 'gmail:ada@example.org', email: 'ada@example.org', name: null, state: 'signed-in', provider: 'gmail' }
  const imap = { id: 'imap:bo@example.net', email: 'bo@example.net', name: null, state: 'signed-in', provider: 'imap' }

  beforeEach(() => {
    vi.resetModules()
    localStorage.clear()
    accounts = [gmail]
    puts = []
    answered = Promise.resolve()
    changes = []
    pictureServices = undefined
    summaries = undefined
    canRun = undefined
    canRunFirst = []
    models = undefined
    asked = 0
    summariesSet = false
    downloads = []
    contactsOn = true
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        const body = JSON.parse(init.body as string) as { summaries?: boolean }
        puts.push({ url, body })
        const change = changes.shift()
        if (change) return change
        if (body.summaries !== undefined) [summaries, summariesSet] = [body.summaries, true]
        return Response.json({ ownRepliesRead: true, name: null, pictureLookups: false, ...(summaries === undefined ? {} : { summaries, summariesSet }) })
      }
      if (url === '/api/models/can-run/summary') {
        asked++
        const first = canRunFirst.shift()
        if (first) return first
      }
      if (url === '/api/models/can-run/summary' && canRun) return Response.json(canRun)
      if (url.startsWith('/api/models/download/') && init?.method === 'POST') { downloads.push(url); return Response.json({}) }
      if (url === '/api/models' && models) return Response.json(models)
      if (url === '/api/accounts') await answered
      if (url === '/api/accounts') return Response.json({ accounts, canSignIn: true, signIn: null })
      if (url === '/api/preferences') return Response.json({ ownRepliesRead: true, name: null, pictureLookups: true, ...(pictureServices === undefined ? {} : { pictureServices }), ...(summaries === undefined ? {} : { summaries, summariesSet }) })
      if (url === '/api/contacts/computer') return Response.json({ available: true, on: contactsOn, failing: false })
      if (url.startsWith('/api/threads')) return Response.json({ me: gmail.email, mine: [gmail.email], threads: [], total: 0, totals: {} })
      return Response.json({ error: 'none' }, { status: 404 })
    }))
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    delete (globalThis as { mailNative?: unknown }).mailNative
  })
  const start = async () => {
    const { App } = await import('./app')
    render(<App />)
  }
  const mail = () => screen.findByRole('navigation', { name: 'Mailboxes' })
  const on = (el: HTMLElement) => el.getAttribute('aria-checked') ?? String((el as HTMLInputElement).checked)

  it('has the switch for summaries of long conversations, which goes back when it is refused (#12)', async () => {
    summaries = true
    changes = [Promise.resolve(Response.json({ error: 'The disk is full.' }, { status: 500 }))]
    await start()
    const summarise = await screen.findByRole('switch', { name: /Summarise long conversations/ })
    // Settings' alone (#739).
    expect(screen.queryByRole('button', { name: 'Write summaries again' })).toBeNull()
    expect(on(summarise)).toBe('true')
    // What it costs, said plainly: here, where nothing else says where Mail's AI runs, it says so (#719, #782).
    expect(document.body.textContent).toContain('Summaries are written on this computer, and your mail doesn’t leave it. Recent conversations get one ahead of time while Fornax4j is running')
    fireEvent.click(summarise)
    expect(on(summarise)).toBe('false')
    await screen.findByText('The disk is full.')
    expect(on(summarise)).toBe('true')
    expect(puts).toEqual([{ url: '/api/preferences', body: { summaries: false } }])
  })

  describe('summaries, offered where this computer can run the model (#706)', () => {
    const MODEL = { model: 'gemma4-e4b-q4', title: 'Gemma 4 E4B (Q4_0, text only)', why: null, download: 4_590_807_392 }
    const summarise = () => screen.findByRole('switch', { name: /Summarise long conversations/ })
    const go = () => fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
    beforeEach(() => { summaries = false })

    it('shows them on, with the download, and keeps and downloads nothing before Continue', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      await screen.findByText(/Continue downloads Gemma 4 E4B, 4\.3 GB/)
      expect(on(await summarise())).toBe('true')
      expect([puts, downloads]).toEqual([[], []])
      go()
      await mail()
      expect(puts).toEqual([{ url: '/api/preferences', body: { summaries: true } }])
      expect(downloads).toEqual(['/api/models/download/summary'])
    })

    it('says so beside Continue too, which is in sight when the switch isn’t, and with it to a screen reader', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      const said = await screen.findByText('Continue turns summaries on and downloads 4.3 GB.')
      const button = screen.getByRole('button', { name: 'Continue' })
      expect(said.closest('.first-look-foot')).toBe(button.closest('.first-look-foot'))
      expect(said.closest('.first-look-scroll')).toBeNull()
      expect(button.getAttribute('aria-describedby')).toBe(said.id)
      fireEvent.click(await summarise())
      expect(screen.queryByText(/Continue turns summaries on/)).toBeNull()
      expect(button.hasAttribute('aria-describedby')).toBe(false)
    })

    it('turned off there, keeps them off and downloads nothing', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      await screen.findByText(/Continue downloads/)
      fireEvent.click(await summarise())
      expect(on(await summarise())).toBe('false')
      expect(screen.queryByText(/Continue downloads/)).toBeNull()
      go()
      await mail()
      expect([puts, downloads]).toEqual([[], []])
    })

    it('with the model here already, downloads nothing and says nothing of it', async () => {
      canRun = { ...MODEL, answer: 'yes', download: 0 }
      await start()
      await waitFor(async () => expect(on(await summarise())).toBe('true'))
      expect(screen.queryByText(/downloads/)).toBeNull()
      expect(screen.getByText('Continue turns summaries on.')).toBeTruthy()
      go()
      await mail()
      expect(puts).toHaveLength(1)
      expect(downloads).toEqual([])
    })

    it.each([
      ['gpu', 'Off, as this computer has no graphics processor that Fornax4j can use.'],
      ['memory', 'Off, as Gemma 4 E4B needs more memory than this computer has for it.'],
      ['disk', 'Off, as there isn’t enough room on this computer for Gemma 4 E4B, 4.3 GB.'],
    ])('has them off where it can’t, and says why: %s', async (why, words) => {
      canRun = { ...MODEL, answer: 'no', why }
      await start()
      expect((await screen.findByText(t => t.startsWith(words))).textContent).toBe(`${words} You can turn summaries on later in Settings › On-device AI.`)
      expect(on(await summarise())).toBe('false')
      go()
      await mail()
      expect([puts, downloads]).toEqual([[], []])
    })

    it('has them off, and claims nothing, when it isn’t known', async () => {
      canRun = { ...MODEL, answer: 'unknown', download: null }
      await start()
      expect(on(await summarise())).toBe('false')
      expect(document.body.textContent).not.toMatch(/Off, as|Continue downloads/)
      go()
      await mail()
      expect([puts, downloads]).toEqual([[], []])
    })

    it('stays, and says why, when the setting can’t be kept; Continue then goes on without them', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      changes = [Promise.resolve(Response.json({ error: 'The disk is full.' }, { status: 500 }))]
      await start()
      await screen.findByText(/Continue downloads/)
      go()
      await screen.findByText('The disk is full.')
      expect(on(await summarise())).toBe('false')
      go()
      await mail()
      expect(downloads).toEqual([])
    })

    it('turned on by hand after that, Continue says what it downloads again, not that it can’t be kept', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      changes = [Promise.resolve(Response.json({ error: 'The disk is full.' }, { status: 500 }))]
      await start()
      await screen.findByText(/Continue downloads/)
      go()
      await screen.findByText('The disk is full.')
      fireEvent.click(await summarise())
      await screen.findByText('Continue also downloads 4.3 GB, for summaries.')
      expect(screen.queryByText('The disk is full.')).toBeNull()
      go()
      await mail()
      expect(downloads).toEqual(['/api/models/download/summary'])
    })

    it('asks again while it isn’t known, or can’t be asked, and no more once it is', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      canRunFirst = [Response.json({ error: 'away' }, { status: 502 }), Response.json({ ...MODEL, answer: 'unknown', download: null })]
      vi.useFakeTimers({ shouldAdvanceTime: true })
      try {
        await start()
        expect(on(await summarise())).toBe('false')
        await act(() => vi.advanceTimersByTimeAsync(5_000))
        expect([asked, on(await summarise())]).toEqual([2, 'false'])
        // There before it has anything to say, or a screen reader wouldn't say it.
        const spoken = (await summarise()).closest('.setting-with-note')!.querySelector('[role="status"]')!
        expect(spoken.textContent).toBe('')
        await act(() => vi.advanceTimersByTimeAsync(5_000))
        expect([asked, on(await summarise())]).toEqual([3, 'true'])
        expect(spoken.textContent).toMatch(/^Summarise long conversations is on\. Continue downloads Gemma 4 E4B/)
        await act(() => vi.advanceTimersByTimeAsync(20_000))
        expect(asked).toBe(3)
      } finally {
        vi.useRealTimers()
      }
    })

    it('asks a service from before it could be asked only once', async () => {
      vi.useFakeTimers({ shouldAdvanceTime: true })
      try {
        await start()
        expect(on(await summarise())).toBe('false')
        await act(() => vi.advanceTimersByTimeAsync(20_000))
        expect(asked).toBe(1)
      } finally {
        vi.useRealTimers()
      }
    })

    it('turned off and on again there, keeps them at once, and Continue downloads the model', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      await screen.findByText(/Continue downloads/)
      fireEvent.click(await summarise())
      fireEvent.click(await summarise())
      await waitFor(() => expect(puts.map(p => p.body)).toEqual([{ summaries: true }]))
      await screen.findByText(/Continue downloads/)
      expect(downloads).toEqual([])
      go()
      await mail()
      expect([puts.length, downloads]).toEqual([1, ['/api/models/download/summary']])
    })

    it('stops asking once the screen has gone', async () => {
      canRun = { ...MODEL, answer: 'unknown', download: null }
      vi.useFakeTimers({ shouldAdvanceTime: true })
      try {
        await start()
        await summarise()
        await act(() => vi.advanceTimersByTimeAsync(0))
        go()
        await mail()
        const before = asked
        await act(() => vi.advanceTimersByTimeAsync(20_000))
        expect([before, asked]).toEqual([1, 1])
      } finally {
        vi.useRealTimers()
      }
    })

    it('an answer that comes after the switch was pressed changes nothing', async () => {
      let answer = (_: Response) => {}
      canRunFirst = [new Promise<Response>(done => (answer = done))]
      await start()
      fireEvent.click(await summarise())
      await waitFor(() => expect(puts).toHaveLength(1))
      fireEvent.click(await summarise())
      await waitFor(() => expect(puts).toHaveLength(2))
      await act(async () => answer(Response.json({ ...MODEL, answer: 'yes' })))
      expect(on(await summarise())).toBe('false')
      go()
      await mail()
      expect(puts.map(p => p.body)).toEqual([{ summaries: true }, { summaries: false }])
      expect(downloads).toEqual([])
    })

    it('on already, stays on, and Continue has only the model downloaded', async () => {
      summaries = true
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      await screen.findByText(/Continue downloads/)
      expect(screen.getByText('Continue also downloads 4.3 GB, for summaries.')).toBeTruthy()
      go()
      await mail()
      expect([puts, downloads]).toEqual([[], ['/api/models/download/summary']])
    })

    it.each([
      ['set the switch', () => (summariesSet = true)],
      ['saw the screen as it was before', () => localStorage.setItem(KEY, 'seen')],
    ])('leaves them off for someone who %s', async (_, had) => {
      had()
      canRun = { ...MODEL, answer: 'yes' }
      await start()
      await waitFor(() => expect(asked).toBe(1))
      await act(async () => {})
      expect(on(await summarise())).toBe('false')
      expect(document.body.textContent).not.toContain('Continue downloads')
      go()
      await mail()
      expect([puts, downloads]).toEqual([[], []])
    })

    it('Continue pressed twice keeps them once; refused, it has the keyboard again', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      const answer = later()
      await start()
      await screen.findByText(/Continue downloads/)
      go()
      go()
      expect(puts).toHaveLength(1)
      // Nothing has the keyboard then, as in a browser once the button with it is disabled.
      const other = document.body.appendChild(document.createElement('input'))
      other.focus()
      other.remove()
      expect(document.activeElement).toBe(document.body)
      await answer(refused())
      await screen.findByText('It couldn’t be saved.')
      expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Continue' }))
      expect(downloads).toEqual([])
    })

    it('turned off while Continue keeps them, downloads nothing', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      const answer = later()
      await start()
      await screen.findByText(/Continue downloads/)
      go()
      fireEvent.click(await summarise())
      await answer(Response.json({ ownRepliesRead: true, name: null, summaries: true, summariesSet: true }))
      await mail()
      expect(puts.map(p => p.body)).toEqual([{ summaries: true }, { summaries: false }])
      expect(downloads).toEqual([])
    })

    it('turned on and off again in Settings, open over it, they stay off here', async () => {
      canRun = { ...MODEL, answer: 'yes' }
      models = { state: 'running', version: '0.4.11', roles: [] }
      // Neither kept yet: only the presses say it was touched.
      later()
      const { here, there } = await inBoth('models', /Summarise long conversations/)
      await screen.findByText(/Continue downloads/)
      expect([here, there].map(on)).toEqual(['true', 'false'])
      fireEvent.click(there)
      fireEvent.click(there)
      expect([here, there].map(on)).toEqual(['false', 'false'])
    })
  })

  it('has the app’s window small from before the page is drawn until Continue, and never once it was seen (#507)', async () => {
    const told: boolean[] = []
    Object.assign(globalThis, { mailNative: { firstRun: (first: boolean) => void told.push(first) } })
    await import('./app')
    expect(told).toEqual([true])
    await start()
    fireEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    expect(told.at(-1)).toBe(false)
    cleanup()
    vi.resetModules()
    told.length = 0
    await start()
    await mail()
    expect(told).toEqual([false])
  })

  it('has only the app’s and the Window menu, and none of the mail’s keys, until Continue; a message being written has them all (#564)', async () => {
    const menus = () => screen.getAllByRole('menuitem').map(m => m.textContent)
    await start()
    await screen.findByRole('heading', { level: 1, name: 'Liberation Mail' })
    await screen.findByRole('heading', { level: 2, name: TITLE })
    expect(menus()).toEqual(['Liberation Mail', 'Window'])
    for (const key of [{ key: 'n', ctrlKey: true, altKey: true }, { key: 'n', ctrlKey: true }]) fireEvent.keyDown(document.body, key)
    const { compose, desk } = await import('./app')
    const { focusedId } = await import('@liberation-data/desk')
    expect(focusedId(desk.getState())).toBe('mail')
    expect(screen.queryByLabelText('Subject')).toBeNull()
    act(() => compose('new'))
    await screen.findByLabelText('Subject')
    expect(menus()).toEqual(['Liberation Mail', 'File', 'Edit', 'View', 'Format', 'Message', 'Window'])
    act(() => desk.focus('mail'))
    expect(menus()).toEqual(['Liberation Mail', 'Window'])
    fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await mail()
    expect(menus()).toContain('Message')
  })

  it('has only those menus while no one has signed in, too, with Close window in Window', async () => {
    accounts = []
    await start()
    await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
    expect(screen.getAllByRole('menuitem').map(m => m.textContent)).toEqual(['Liberation Mail', 'Window'])
    fireEvent.click(screen.getByRole('menuitem', { name: 'Window' }))
    await screen.findByRole('menuitem', { name: /^Close window/ })
  })

  describe('its keys and menus in the desktop app (#564)', () => {
    const close = vi.fn()
    const minimize = vi.fn()
    beforeEach(() => {
      close.mockClear()
      minimize.mockClear()
      Object.assign(globalThis, { mailNative: { platform: 'linux', quit: () => {}, window: { minimize, zoom: () => {}, close, state: () => ({ focused: true, zoomed: false, fullScreen: false }), onState: () => () => {} } } })
    })
    /** Whether the page left the key to the browser, or to the field it was pressed in. */
    const press = (key: string, more: object = {}, at: Element = document.activeElement ?? document.body) => {
      let left = true
      act(() => void (left = fireEvent.keyDown(at, { key, ctrlKey: true, ...more })))
      return left
    }
    const menus = () => screen.getAllByRole('menuitem').map(m => m.textContent)
    const BARE = ['Liberation Mail', 'Window']

    it('has them so before the accounts are known, and again once the last account is signed out of', async () => {
      let answer = () => {}
      answered = new Promise(done => (answer = done))
      await start()
      expect(menus()).toEqual(BARE)
      await act(async () => answer())
      fireEvent.click(await screen.findByRole('button', { name: 'Continue' }))
      await mail()
      expect(menus()).toContain('File')
      accounts = [{ ...gmail, state: 'signed-out' }]
      const { refreshAccounts } = await import('./accounts')
      await act(() => refreshAccounts())
      await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
      expect(menus()).toEqual(BARE)
    })

    it('Ctrl+W and Ctrl+M are the app’s window’s, once each', async () => {
      await start()
      await screen.findByRole('heading', { name: TITLE })
      press('m')
      expect(minimize).toHaveBeenCalledOnce()
      press('w')
      press('w', { repeat: true })
      expect(close).toHaveBeenCalledOnce()
    })

    it('Settings, by its key, has only those menus too, and Ctrl+W closes it, not Mail; the text size’s keys work', async () => {
      await start()
      await screen.findByRole('heading', { name: TITLE })
      const settings = () => document.querySelector('[data-desk-window="settings"]')
      press(',')
      await waitFor(() => expect(settings()).not.toBeNull())
      expect(menus().slice(0, 2)).toEqual(BARE)
      expect(menus()).not.toContain('File')
      press('n')
      expect(screen.queryByLabelText('Subject')).toBeNull()
      press('w')
      await waitFor(() => expect(settings()).toBeNull())
      expect(close).not.toHaveBeenCalled()
      const { textScale } = await import('@liberation-data/desk')
      press('=')
      expect(textScale()).toBeGreaterThan(1)
      press('0')
      expect(textScale()).toBe(1)
    })

    it('Ctrl+Z in a sign-in’s field is the field’s', async () => {
      accounts = []
      await start()
      fireEvent.click(await screen.findByRole('button', { name: /another server…$/ }))
      fireEvent.click(await screen.findByText('Zoho Mail'))
      const field = (await screen.findAllByRole('textbox'))[0]!
      field.focus()
      expect(press('z', {}, field)).toBe(true)
    })
  })

  it('minimized in a browser tab, comes back from Window (#564)', async () => {
    await start()
    await screen.findByRole('heading', { name: TITLE })
    const { desk } = await import('./app')
    const { focusedId } = await import('@liberation-data/desk')
    act(() => desk.minimize('mail'))
    expect(focusedId(desk.getState())).toBeNull()
    expect(screen.getAllByRole('menuitem').map(m => m.textContent)).toEqual(['Liberation Mail', 'Window'])
    fireEvent.click(screen.getByRole('menuitem', { name: 'Window' }))
    fireEvent.click(screen.getByRole('menuitem', { name: /^Liberation Mail.*0$/ }))
    expect(focusedId(desk.getState())).toBe('mail')
  })

  it('has it small while no one has signed in yet, too', async () => {
    const told: boolean[] = []
    Object.assign(globalThis, { mailNative: { firstRun: (first: boolean) => void told.push(first) } })
    accounts = []
    await start()
    await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
    expect(told).not.toContain(false)
  })

  it('is shown once to someone who had accounts before it, each line as it is set; Continue goes on to the mail, for good', async () => {
    await start()
    await screen.findByRole('heading', { name: TITLE })
    expect(screen.queryByRole('navigation', { name: 'Mailboxes' })).toBeNull()
    expect(on(await screen.findByRole('switch', { name: /^Suggest people from this computer’s contacts/ }))).toBe('true')
    expect(on(screen.getByRole('switch', { name: /^Load pictures from the web/ }))).toBe('false')
    expect(on(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))).toBe('true')
    expect(on(screen.getByRole('switch', { name: /^Play sounds for new and sent mail/ }))).toBe('true')
    // Only the desktop app looks for new versions.
    expect(screen.queryByRole('switch', { name: /^Check for new versions/ })).toBeNull()
    expect(document.body.textContent).toContain('Newsletters and notifications go to Quiet in the sidebar')
    const go = screen.getByRole('button', { name: 'Continue' })
    expect(document.activeElement).toBe(go)
    fireEvent.click(go)
    await mail()
    expect(screen.queryByRole('heading', { name: TITLE })).toBeNull()
    expect(puts).toEqual([])
    cleanup()
    vi.resetModules()
    await start()
    await mail()
    expect(screen.queryByRole('heading', { name: TITLE })).toBeNull()
  })

  it('comes after the first sign-in, and not again after signing out of every account', async () => {
    accounts = []
    await start()
    await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
    const { refreshAccounts } = await import('./accounts')
    accounts = [gmail]
    await act(() => refreshAccounts())
    fireEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    await mail()
    accounts = []
    await act(() => refreshAccounts())
    await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
    expect(localStorage.getItem(KEY)).toBe('seen 2')
    accounts = [gmail]
    await act(() => refreshAccounts())
    await mail()
  })

  it('a switch there is the setting itself', async () => {
    await start()
    fireEvent.click(await screen.findByRole('switch', { name: /^Load pictures from the web/ }))
    expect(localStorage.getItem('mail.loadImages')).toBe('1')
    fireEvent.click(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))
    await waitFor(() => expect(puts).toEqual([{ url: '/api/preferences', body: { pictureLookups: false } }]))
    fireEvent.click(await screen.findByRole('switch', { name: /^Suggest people from this computer’s contacts/ }))
    await waitFor(() => expect(puts[1]).toEqual({ url: '/api/contacts/computer', body: { on: false } }))
  })

  it('in the desktop app has the switch for new versions too', async () => {
    const setAutomatic = vi.fn()
    const state = { version: '0.1.1', automatic: true, checking: false, checkedAt: null, error: null, update: null, notUpdated: null, announce: false }
    ;(globalThis as { mailNative?: unknown }).mailNative = { platform: 'win32', updates: { state: () => state, onState: () => () => {}, setAutomatic } }
    await start()
    const daily = await screen.findByRole('switch', { name: /^Check for new versions every day/ })
    expect(on(daily)).toBe('true')
    fireEvent.click(daily)
    expect(setAutomatic).toHaveBeenCalledWith(false)
  })

  it('until the accounts are known draws no mail, which would open a message and mark it read', async () => {
    let answer = () => {}
    answered = new Promise(done => (answer = done))
    await start()
    await act(async () => {})
    expect(screen.queryByRole('navigation', { name: 'Mailboxes' })).toBeNull()
    expect(screen.queryByRole('heading', { name: TITLE })).toBeNull()
    await act(async () => answer())
    await screen.findByRole('heading', { name: TITLE })
  })

  it('leaves the keyboard in a message being written when it comes', async () => {
    let answer = () => {}
    answered = new Promise(done => (answer = done))
    await start()
    const { compose } = await import('./app')
    act(() => compose('new'))
    const subject = await screen.findByLabelText('Subject')
    subject.focus()
    await act(async () => answer())
    await screen.findByRole('heading', { name: TITLE })
    expect(document.activeElement).toBe(subject)
  })

  it('and Settings, open over it, say the same', async () => {
    await start()
    const { desk } = await import('./app')
    const { openSettings } = await import('@liberation-data/desk/react')
    for (const [page, name] of [['privacy', /^Look up sender pictures/], ['accounts', /^Suggest people from this computer’s contacts/]] as const) {
      await screen.findByRole('switch', { name })
      act(() => openSettings(desk, page))
      const both = await waitFor(() => {
        const found = screen.getAllByRole('switch', { name })
        expect(found.map(on)).toEqual(['true', 'true'])
        return found
      })
      fireEvent.click(both.find(s => s.closest('[data-desk-window="settings"]'))!)
      await waitFor(() => expect(screen.getAllByRole('switch', { name }).map(on)).toEqual(['false', 'false']))
    }
  })

  /** Settings open over it on [page]: the switch [name] in each, the first look's and Settings'. */
  const inBoth = async (page: string, name: RegExp) => {
    await start()
    const { desk } = await import('./app')
    const { openSettings } = await import('@liberation-data/desk/react')
    await screen.findByRole('switch', { name })
    act(() => openSettings(desk, page))
    await waitFor(() => expect(screen.getAllByRole('switch', { name })).toHaveLength(2))
    const all = screen.getAllByRole('switch', { name })
    const inSettings = (s: HTMLElement) => Boolean(s.closest('[data-desk-window="settings"]'))
    return { here: all.find(s => !inSettings(s))!, there: all.find(inSettings)! }
  }
  const later = () => {
    let answer: (r: Response) => void = () => {}
    changes.push(new Promise(done => (answer = done)))
    return (r: Response) => act(async () => answer(r))
  }
  const refused = () => Response.json({ error: 'It couldn’t be saved.' }, { status: 500 })

  it.each([
    ['privacy', /^Look up sender pictures/, { ownRepliesRead: true, name: null, pictureLookups: false }],
    ['accounts', /^Suggest people from this computer’s contacts/, { available: true, on: false, failing: false }],
  ] as const)('a change refused goes back to what is kept, not to what was drawn when it was pressed (%s)', async (page, name, off) => {
    const { here, there } = await inBoth(page, name)
    const [first, second] = [later(), later()]
    fireEvent.click(here)
    fireEvent.click(there)
    await second(Response.json(off))
    await first(refused())
    expect([here, there].map(on)).toEqual(['false', 'false'])
    expect((await screen.findByRole('alert')).textContent).toContain('It couldn’t be saved.')
  })

  it('sender pictures turned off in Settings stay off when a press here is refused', async () => {
    const { here, there } = await inBoth('privacy', /^Look up sender pictures/)
    const { Avatar } = await import('./ui')
    const { container } = render(<Avatar id="shop@example.org" picture="/api/pictures/abc" />)
    expect(container.querySelector('img')).not.toBeNull()
    const [first, second] = [later(), later()]
    fireEvent.click(here)
    fireEvent.click(there)
    await second(Response.json({ ownRepliesRead: true, name: null, pictureLookups: false }))
    await first(refused())
    expect(container.querySelector('img')).toBeNull()
  })

  it('a contacts switch pressed twice stays as pressed while the first press is answered', async () => {
    const { here, there } = await inBoth('accounts', /^Suggest people from this computer’s contacts/)
    const [first, second] = [later(), later()]
    fireEvent.click(here)
    fireEvent.click(here)
    await first(Response.json({ available: true, on: false, failing: false }))
    expect(on(here)).toBe('true')
    await waitFor(() => expect(puts.map(p => p.body)).toEqual([{ on: false }, { on: true }]))
    // The second refused: the first is what is kept.
    contactsOn = false
    await second(refused())
    expect([here, there].map(on)).toEqual(['false', 'false'])
  })

  it('a change still being saved at Continue reaches Settings', async () => {
    const { here, there } = await inBoth('accounts', /^Suggest people from this computer’s contacts/)
    const saved = later()
    fireEvent.click(here)
    fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await mail()
    await saved(Response.json({ available: true, on: false, failing: false }))
    expect(on(there)).toBe('false')
  })

  describe('asking Gravatar for pictures (#482)', () => {
    const gravatar = () => screen.findByRole('switch', { name: /^Ask Gravatar and DuckDuckGo for pictures/ })
    const kept = (body: object) => Response.json({ ownRepliesRead: true, name: null, pictureLookups: true, pictureServices, ...body })

    it('is off, and Continue leaves it so: nobody is asked unless it is turned on', async () => {
      pictureServices = false
      await start()
      expect(on(await gravatar())).toBe('false')
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      await act(async () => {})
      expect(puts).toEqual([])
    })

    it('turned on here, it is kept', async () => {
      pictureServices = false
      changes.push(Promise.resolve(kept({ pictureServices: true })))
      await start()
      fireEvent.click(await gravatar())
      await waitFor(() => expect(puts).toEqual([{ url: '/api/preferences', body: { pictureServices: true } }]))
      expect(on(await gravatar())).toBe('true')
    })

    it('turned on here and refused, it is off again, and says why', async () => {
      pictureServices = false
      changes.push(Promise.resolve(refused()))
      await start()
      fireEvent.click(await gravatar())
      expect((await screen.findByRole('alert')).textContent).toContain('It couldn’t be saved.')
      expect(on(await gravatar())).toBe('false')
    })

    it('turned on here and kept, but the answer lost, it shows on (#561)', async () => {
      pictureServices = false
      await start()
      const it = await gravatar()
      changes.push(Promise.reject(new TypeError('Failed to fetch')))
      pictureServices = true
      fireEvent.click(it)
      expect((await screen.findByRole('alert')).textContent).toContain('Mail couldn’t reach its service.')
      await waitFor(() => expect(on(it)).toBe('true'))
    })

    // `due`: signed in with 0.1.2, and Continue never pressed.
    it.each(['seen', 'due'])('someone who comes from 0.1.2, which kept “%s”, sees the screen once more, in its small window', async was => {
      pictureServices = false
      localStorage.setItem(KEY, was)
      const told: boolean[] = []
      Object.assign(globalThis, { mailNative: { firstRun: (first: boolean) => void told.push(first) } })
      await start()
      expect(told).toEqual([true])
      expect(on(await gravatar())).toBe('false')
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      expect(told.at(-1)).toBe(false)
      cleanup()
      vi.resetModules()
      await start()
      await mail()
      expect(screen.queryByRole('heading', { name: TITLE })).toBeNull()
      expect(puts).toEqual([])
    })

    it('has nothing to change while no sender pictures are looked up', async () => {
      pictureServices = true
      changes.push(Promise.resolve(kept({ pictureLookups: false })))
      await start()
      fireEvent.click(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))
      const it = await gravatar()
      await waitFor(() => expect(it.hasAttribute('disabled') || it.getAttribute('aria-disabled') === 'true').toBe(true))
      expect(on(it)).toBe('false')
    })

    it('isn’t there with a service from before it', async () => {
      await start()
      await screen.findByRole('switch', { name: /^Look up sender pictures/ })
      expect(screen.queryByRole('switch', { name: /^Ask Gravatar/ })).toBeNull()
    })
  })

  it('sender pictures turned off here and refused after Continue are drawn again', async () => {
    await start()
    const { Avatar } = await import('./ui')
    const { container } = render(<Avatar id="shop@example.org" picture="/api/pictures/abc" />)
    const answer = later()
    fireEvent.click(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))
    expect(container.querySelector('img')).toBeNull()
    fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
    await mail()
    await answer(refused())
    expect(container.querySelector('img')).not.toBeNull()
  })

  it('the switches stay when Settings opens over them while the service is away', async () => {
    await start()
    const names = [/^Look up sender pictures/, /^Suggest people from this computer’s contacts/]
    for (const name of names) await screen.findByRole('switch', { name })
    // As the app answers for a service that is starting again.
    const well = fetch
    const away = vi.fn(async (url: string, init?: RequestInit) => (url === '/api/accounts' ? well(url, init) : Response.json({ error: 'The Mail service is starting' }, { status: 503 })))
    vi.stubGlobal('fetch', away)
    const { desk } = await import('./app')
    const { openSettings } = await import('@liberation-data/desk/react')
    for (const page of ['privacy', 'accounts']) act(() => openSettings(desk, page))
    await waitFor(() => expect(away.mock.calls.map(c => c[0])).toEqual(expect.arrayContaining(['/api/preferences', '/api/contacts/computer'])))
    await act(async () => {})
    for (const name of names) expect(screen.getAllByRole('switch', { name }).length).toBeGreaterThan(0)
  })

  it('Download attachments, changed twice and both refused, goes back to what is kept', async () => {
    localStorage.setItem(KEY, 'seen 2')
    const well = fetch
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) =>
      url === '/api/preferences' && !init?.method ? Response.json({ ownRepliesRead: true, name: null, downloadAttachments: 'recent' }) : well(url, init)))
    await start()
    const { desk } = await import('./app')
    const { downloadChoice } = await import('./attachments')
    const { openSettings } = await import('@liberation-data/desk/react')
    act(() => openSettings(desk, 'reading'))
    const [first, second] = [later(), later()]
    await screen.findByRole('radio', { name: /^Only when opened/ })
    // The list has an All of its own.
    fireEvent.click(screen.getAllByRole('radio', { name: /^All/ }).find(r => r.closest('.download-choice'))!)
    fireEvent.click(screen.getByRole('radio', { name: /^Only when opened/ }))
    await first(refused())
    expect(downloadChoice()).toBe('opened')
    await second(refused())
    expect(downloadChoice()).toBe('recent')
    expect(screen.getByRole<HTMLInputElement>('radio', { name: /^Recent/ }).checked).toBe(true)
  })

  it('says nothing of Quiet for a Gmail account signed out of its mail', async () => {
    accounts = [imap, { ...gmail, state: 'signed-out' }]
    await start()
    await screen.findByRole('heading', { name: TITLE })
    expect(document.body.textContent).not.toContain('Quiet in the sidebar')
  })

  it('says nothing of Quiet with no Gmail account, whose sorting it is', async () => {
    accounts = [imap]
    await start()
    await screen.findByRole('heading', { name: TITLE })
    expect(document.body.textContent).not.toContain('Quiet in the sidebar')
  })

  it('with storage refused, is asked once a start, not each time the window opens', async () => {
    vi.stubGlobal('localStorage', { getItem() { throw new Error('refused') }, setItem() { throw new Error('refused') }, removeItem() {}, clear() {} })
    await start()
    fireEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    await mail()
    cleanup()
    const { App } = await import('./app')
    render(<App />)
    await mail()
  })
})
