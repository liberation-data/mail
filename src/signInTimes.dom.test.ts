// @vitest-environment happy-dom
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { RunTime } from './accounts'

/*
 * Signed out of, none of an account's copies are kept until a sign-in to it completes (#814). One the page didn't see
 * finish is told from the service's answers by their times, never from one asked for before the sign-out (#844). Against a
 * made-up service, with the desktop app's own keeper of the copies (electron/page-copies.cjs).
 */

const ID = 'gmail:ada@example.org'
const ADA = 'ada@example.org'

describe('a sign-in the page didn’t see finish', () => {
  const at = (n: number, started = 100, run = 'run-b'): RunTime => ({ started, run, n })
  let listed: { id: string; handle?: string; signedInAt: RunTime | null }[]
  let now: RunTime
  let leaving: string[]
  /** The app's note of the sign-outs asked for and not said to be done, as electron/signed-out.cjs keeps it. */
  let underWay: string[]
  let signOutAnswers: () => Response | Promise<Response>
  let signIn: object | null
  /** What the app holds back: the accounts refused, as electron/page-copies.cjs does. */
  let refused: () => boolean
  const answer = () => Response.json({ accounts: listed.map(a => ({ ...a, email: ADA, name: null, state: a.signedInAt ? 'signed-in' : 'signed-out', provider: 'gmail', contacts: null })), now, leaving, canSignIn: true, signIn })

  beforeEach(async () => {
    vi.resetModules()
    vi.stubEnv('VITE_MAIL_SOURCE', 'service')
    listed = [{ id: ID, signedInAt: at(1) }]
    now = at(1)
    leaving = []
    underWay = []
    signIn = null
    signOutAnswers = () => {
      listed = []
      now = at(2)
      return Response.json({ removed: ID, revoked: true, at: now })
    }
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts') return answer()
      if (init?.method === 'DELETE') {
        underWay = [ID]
        return signOutAnswers()
      }
      if (url.startsWith('/api/threads')) return Response.json({ threads: [], next: null, me: null, mine: [] })
      return Response.json({})
    }))
    const { mkdtempSync } = await import('node:fs')
    const { tmpdir } = await import('node:os')
    const { join } = await import('node:path')
    // @ts-expect-error: plain JavaScript, the desktop app's.
    const { createPageCopies } = await import('../electron/page-copies.cjs')
    const copies = createPageCopies(mkdtempSync(join(tmpdir(), 'sign-in-times-')))
    refused = () => !copies.put('draft', 'd-1', ADA, '{}')
    vi.stubGlobal('mailNative', {
      signedOut: (id: string, accounts: string[], time: RunTime | null) => {
        underWay = underWay.filter(u => u !== id)
        accounts.forEach(a => copies.eraseAccount(a, time))
      },
      signingOut: () => underWay,
      signedIn: (accounts: string[], time?: RunTime) => copies.signedIn(accounts, time ?? null),
      startSignIn: async () => ({ ok: true }),
    })
  })
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
  })
  /** The page as it starts, or loads again: its own memory of the sign-out gone. */
  const page = async () => {
    vi.resetModules()
    const mod = await import('./accounts')
    await mod.refreshAccounts()
    return mod
  }

  it('finished in the browser after Cancel, has its copies kept again', async () => {
    const { signOut, signIn: start, isSignedOutOf, refreshAccounts } = await page()
    await signOut(ID)
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    signIn = { state: 'waiting' }
    let pressed = false
    expect(await start(fetch, async () => void (pressed = true), () => pressed)).toEqual({ cancelled: true })
    listed = [{ id: ID, signedInAt: at(3) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('finished as the page loads again, has the app keep its copies again', async () => {
    await (await page()).signOut(ID)
    listed = [{ id: ID, signedInAt: at(3) }]
    expect(refused()).toBe(true)
    await page()
    expect(refused()).toBe(false)
  })

  it('isn’t taken from a list asked for before the sign-out, by this page or one loaded since', async () => {
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    await signOut(ID)
    listed = [{ id: ID, signedInAt: at(1) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    await page()
    expect(refused()).toBe(true)
  })

  it('is taken from a service started again since, not from the one before', async () => {
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    await signOut(ID)
    for (const before of [at(1), at(9, 50, 'run-a'), at(9, 100, 'run-of-the-same-time')]) {
      listed = [{ id: ID, signedInAt: before }]
      await refreshAccounts()
      expect([isSignedOutOf(ADA, ID), refused()], JSON.stringify(before)).toEqual([true, true])
    }
    listed = [{ id: ID, signedInAt: at(0, 200, 'run-c') }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('heard of before the sign-out’s own answer, is told to the app again after it', async () => {
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    signOutAnswers = async () => {
      // Another window signed in to it again meanwhile.
      listed = [{ id: ID, signedInAt: at(3) }]
      await refreshAccounts()
      return Response.json({ revoked: true, at: at(2) })
    }
    await signOut(ID)
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('a sign-out the service didn’t answer counts once the account is listed no more, until a later sign-in', async () => {
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    signOutAnswers = () => Promise.reject(new Error('gone'))
    expect((await signOut(ID)).error).toBe('Mail couldn’t reach its service.')
    // Still listed: nothing is dropped on doubt.
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    listed = []
    now = at(0, 200, 'run-c')
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    listed = [{ id: ID, signedInAt: at(1) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    listed = [{ id: ID, signedInAt: at(1, 200, 'run-c') }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('a sign-out that failed isn’t taken to have happened while the service has the account on its way out (#252)', async () => {
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    const was = listed
    signOutAnswers = () => {
      // Its answer lost, and still under way.
      listed = []
      leaving = [ID]
      return Response.json({ error: 'The Mail service did not answer (TimeoutError)' }, { status: 502 })
    }
    await signOut(ID)
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    // It failed: listed again. Then tried again, and done.
    leaving = []
    listed = was
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    listed = []
    now = at(4)
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
  })

  it('a sign-out asked for by a page that loaded again before its answer counts once the account is listed no more', async () => {
    const first = await page()
    let answered: (r: Response) => void = () => {}
    signOutAnswers = () => new Promise<Response>(r => (answered = r))
    void first.signOut(ID)
    await vi.waitFor(() => expect(underWay).toEqual([ID]))
    // The page since: the service still has it, then has it on its way out.
    const { refreshAccounts, isSignedOutOf } = await page()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    listed = []
    leaving = [ID]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    leaving = []
    now = at(2)
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused(), underWay]).toEqual([true, true, []])
    // A sign-in since lifts it, and a list from before doesn't.
    listed = [{ id: ID, signedInAt: at(1) }]
    await refreshAccounts()
    expect(refused()).toBe(true)
    listed = [{ id: ID, signedInAt: at(3) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    answered(Response.json({ revoked: true, at: at(2) }))
  })

  it('signed out of beside another of its address on its way out, leaves that one’s copies until it is out too, as it may fail', async () => {
    const IMAP = 'imap:ada@example.org'
    underWay = [ID]
    listed = [{ id: IMAP, handle: `${ADA}/imap`, signedInAt: at(1) }]
    leaving = [ID]
    const { signOut, refreshAccounts, isSignedOutOf } = await page()
    await signOut(IMAP)
    // A draft that names the address is the other's.
    expect([isSignedOutOf(ADA, IMAP), isSignedOutOf(`${ADA}/imap`), isSignedOutOf(ADA), refused()]).toEqual([true, true, false, false])
    leaving = []
    listed = [{ id: ID, signedInAt: at(1) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA), refused()]).toEqual([false, false])
    listed = []
    now = at(4)
    await refreshAccounts()
    expect([isSignedOutOf(ADA), refused()]).toEqual([true, true])
  })

  it('a sign-in’s answer from before the sign-out, come after it, doesn’t lift it', async () => {
    const { signOut, signIn: start, isSignedOutOf, whenSignedOut } = await page()
    signIn = { state: 'signed-in', email: ADA }
    const before = answer()
    let arrive: ((r: Response) => void) | null = null
    // Its first answer only: what it asks after goes as the page's does.
    const started = start((url, init) => (arrive ? fetch(url, init) : new Promise<Response>(r => (arrive = r))), async () => {})
    await new Promise(r => setTimeout(r))
    // Comes before the list asked for after the sign-out, which is held until the sign-in has had it.
    const fetched = fetch
    let on: () => void = () => {}
    const held = new Promise<void>(r => (on = r))
    vi.stubGlobal('fetch', async (url: string, init?: RequestInit) => {
      if (url === '/api/accounts') await held
      return fetched(url, init)
    })
    const gone = new Promise<void>(r => whenSignedOut(() => r()))
    const out = signOut(ID)
    await gone
    arrive!(before)
    await new Promise(r => setTimeout(r))
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    on()
    await Promise.all([out, started])
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
  })

  it('a sign-out with no answer counts though a sign-in from before it is heard of after', async () => {
    const { signOut, addGnomeAccount, refreshAccounts, isSignedOutOf } = await page()
    const fetched = fetch
    signOutAnswers = () => Promise.reject(new Error('gone'))
    const down: typeof fetch = async (url, init) => (url === '/api/accounts' ? new Response(null, { status: 503 }) : fetched(url, init))
    await signOut(ID, down)
    await addGnomeAccount('g-1', async (url, init) => (init?.method === 'POST' ? Response.json({ id: ID, email: ADA, signedInAt: at(1) }) : down(url, init)))
    listed = []
    now = at(2)
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
  })

  it('a sign-out with no answer, its account signed in to again here, isn’t taken from a list asked for between', async () => {
    const { signOut, addGnomeAccount, refreshAccounts, isSignedOutOf } = await page()
    const fetched = fetch
    signOutAnswers = () => Promise.reject(new Error('gone'))
    const down: typeof fetch = async (url, init) => (url === '/api/accounts' ? new Response(null, { status: 503 }) : fetched(url, init))
    await signOut(ID, down)
    // No list: nothing is known of it yet.
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
    listed = []
    now = at(2)
    const between = answer()
    let arrive: (r: Response) => void = () => {}
    const late = refreshAccounts(() => new Promise<Response>(r => (arrive = r)))
    // Signed in to again, the list after it not come yet.
    await addGnomeAccount('g-1', async (url, init) => (init?.method === 'POST' ? Response.json({ id: ID, email: ADA, signedInAt: at(3) }) : down(url, init)))
    arrive(between)
    await late
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('a sign-out with no answer, its account signed in to again here with no time from the service, isn’t taken from a list asked for between', async () => {
    const { signOut, addGnomeAccount, refreshAccounts, isSignedOutOf } = await page()
    const fetched = fetch
    signOutAnswers = () => Promise.reject(new Error('gone'))
    const down: typeof fetch = async (url, init) => (url === '/api/accounts' ? new Response(null, { status: 503 }) : fetched(url, init))
    await signOut(ID, down)
    let arrive: (r: Response) => void = () => {}
    const late = refreshAccounts(() => new Promise<Response>(r => (arrive = r)))
    await addGnomeAccount('g-1', async (url, init) => (init?.method === 'POST' ? Response.json({ id: ID, email: ADA }) : down(url, init)))
    arrive(Response.json({ accounts: [], canSignIn: true, signIn: null }))
    await late
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('a sign-out with no answer, its account signed in to again here, isn’t taken from older lists, one with it and one without', async () => {
    const { signOut, addGnomeAccount, refreshAccounts, isSignedOutOf } = await page()
    const fetched = fetch
    signOutAnswers = () => Promise.reject(new Error('gone'))
    const down: typeof fetch = async (url, init) => (url === '/api/accounts' ? new Response(null, { status: 503 }) : fetched(url, init))
    await signOut(ID, down)
    const held: ((r: Response) => void)[] = []
    const late = [0, 1].map(() => refreshAccounts(() => new Promise<Response>(r => held.push(r))))
    await addGnomeAccount('g-1', async (url, init) => (init?.method === 'POST' ? Response.json({ id: ID, email: ADA, signedInAt: at(3) }) : down(url, init)))
    held[0]!(answer())
    await late[0]
    listed = []
    now = at(2)
    held[1]!(answer())
    await late[1]
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })

  it('with no time from the service, is only one the page saw finish', async () => {
    const { signOut, signIn: start, refreshAccounts, isSignedOutOf } = await page()
    signOutAnswers = () => {
      listed = []
      return Response.json({ revoked: true })
    }
    await signOut(ID)
    listed = [{ id: ID, signedInAt: at(9) }]
    await refreshAccounts()
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([true, true])
    signIn = { state: 'signed-in', email: ADA }
    await start(fetch, async () => {})
    expect([isSignedOutOf(ADA, ID), refused()]).toEqual([false, false])
  })
})
