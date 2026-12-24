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
  let pictureServices: boolean | null | undefined
  let pictureLookups = true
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
    pictureLookups = true
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (init?.method === 'PUT') {
        puts.push({ url, body: JSON.parse(init.body as string) })
        const change = changes.shift()
        if (change) return change
        return Response.json({ ownRepliesRead: true, name: null, pictureLookups: false })
      }
      if (url === '/api/accounts') await answered
      if (url === '/api/accounts') return Response.json({ accounts, canSignIn: true, signIn: null })
      if (url === '/api/preferences') return Response.json({ ownRepliesRead: true, name: null, pictureLookups, ...(pictureServices === undefined ? {} : { pictureServices }) })
      if (url === '/api/contacts/computer') return Response.json({ available: true, on: true, failing: false })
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
    await waitFor(() => expect(localStorage.getItem(KEY)).toBe('due'))
    const { refreshAccounts } = await import('./accounts')
    accounts = [gmail]
    await act(() => refreshAccounts())
    fireEvent.click(await screen.findByRole('button', { name: 'Continue' }))
    await mail()
    accounts = []
    await act(() => refreshAccounts())
    await screen.findByRole('heading', { name: 'Welcome to Liberation Mail' })
    expect(localStorage.getItem(KEY)).toBe('seen')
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
    const state = { version: '0.1.1', automatic: true, checking: false, checkedAt: null, error: null, update: null, announce: false }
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

    it('shows on, and the service is told so only at Continue: until then it asks nothing', async () => {
      pictureServices = null
      await start()
      expect(on(await gravatar())).toBe('true')
      expect(puts).toEqual([])
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      await waitFor(() => expect(puts).toEqual([{ url: '/api/preferences', body: { settingsSeen: true } }]))
    })

    it('turned off here, it is never turned on', async () => {
      pictureServices = null
      changes.push(Promise.resolve(kept({ pictureServices: false })))
      await start()
      fireEvent.click(await gravatar())
      await waitFor(() => expect(on(screen.getByRole('switch', { name: /^Ask Gravatar/ }))).toBe('false'))
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      await act(async () => {})
      expect(puts).toEqual([{ url: '/api/preferences', body: { pictureServices: false } }])
    })

    it('turned off here and Continue pressed before that is answered: not turned on either', async () => {
      pictureServices = null
      await start()
      const answer = later()
      fireEvent.click(await gravatar())
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      await answer(kept({ pictureServices: false }))
      expect(puts.map(p => p.body)).toEqual([{ pictureServices: false }])
    })

    it('someone who has been through first run is not asked again: it is on', async () => {
      pictureServices = null
      localStorage.setItem(KEY, 'seen')
      await start()
      await mail()
      await waitFor(() => expect(puts.map(p => p.body)).toEqual([{ settingsSeen: true }]))
    })

    it.each(['before', 'after'])('turned off here and refused %s Continue: never turned on, at the next start either', async when => {
      pictureServices = null
      await start()
      const answer = later()
      fireEvent.click(await gravatar())
      if (when === 'before') await answer(refused())
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      if (when === 'after') await answer(refused())
      await act(async () => {})
      cleanup()
      vi.resetModules()
      await start()
      await mail()
      await act(async () => {})
      expect(puts.map(p => p.body)).toEqual([{ pictureServices: false }])
      // And Settings says so.
      const { ServicePictureLookups } = await import('./settingsRows')
      render(<ServicePictureLookups />)
      expect(on(await gravatar())).toBe('false')
    })

    it('Continue pressed before the switch could be shown: never turned on by itself, and shown off', async () => {
      pictureServices = null
      const well = globalThis.fetch
      let settings!: () => void
      const late = new Promise<void>(done => (settings = done))
      vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
        if (url === '/api/preferences' && !init?.method) await late
        return well(url, init)
      }))
      await start()
      const go = await screen.findByRole('button', { name: 'Continue' })
      expect(screen.queryByRole('switch', { name: /^Ask Gravatar/ })).toBeNull()
      fireEvent.click(go)
      await mail()
      await act(async () => settings())
      const { ServicePictureLookups } = await import('./settingsRows')
      render(<ServicePictureLookups />)
      expect(on(await gravatar())).toBe('false')
      expect(puts).toEqual([])
    })

    it('Continue with no sender pictures looked up: shown off, so not turned on with them later', async () => {
      pictureServices = null
      changes.push(Promise.resolve(kept({ pictureLookups: false, pictureServices: null })), Promise.resolve(kept({ pictureServices: null })))
      await start()
      await gravatar()
      pictureLookups = false
      fireEvent.click(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))
      fireEvent.click(screen.getByRole('button', { name: 'Continue' }))
      await mail()
      const { ServicePictureLookups } = await import('./settingsRows')
      render(<ServicePictureLookups />)
      fireEvent.click(await screen.findByRole('switch', { name: /^Look up sender pictures/ }))
      await act(async () => {})
      expect(on(await gravatar())).toBe('false')
      expect(puts.map(p => p.body)).toEqual([{ pictureLookups: false }, { pictureLookups: true }])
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
    localStorage.setItem(KEY, 'seen')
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
