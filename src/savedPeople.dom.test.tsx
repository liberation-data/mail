// @vitest-environment happy-dom
import { createDesk } from '@liberation-data/desk'
import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { SavedPerson } from './savedPeople'

vi.mock('./source', async original => ({ ...(await original<typeof import('./source')>()), SOURCE: 'service' }))

const { forgetSavedPeople, readSavedPeople, savedAt, savedPeople, savedPeopleChanged, setSavedPeople } = await import('./savedPeople')
const { signOut, suggestContacts, useComputerContacts } = await import('./accounts')
const { savedName, SenderName } = await import('./senderCard')
const { DeskShell } = await import('@liberation-data/desk/react')
const { allThreads, replaceThreads } = await import('./store')
const { THREADS } = await import('./data')

const TESS: SavedPerson = { name: 'Mum', also: [], addresses: ['tess@harbourside.example', 'tess@home.example'] }
const answering = (...answers: (readonly SavedPerson[] | number)[]) =>
  vi.fn(async () => {
    const a = answers.shift()!
    return typeof a === 'number' ? new Response('', { status: a }) : new Response(JSON.stringify({ people: a }))
  })
let clock = Date.now()

describe('who is in the address books (#499)', () => {
  beforeEach(() => {
    clock += 3_600_000
    forgetSavedPeople()
  })
  afterEach(() => {
    cleanup()
    vi.unstubAllGlobals()
  })

  it('is asked of the service once a minute at most, and the same answer changes nothing', async () => {
    const ask = answering([TESS], [TESS], [])
    await readSavedPeople(ask, clock)
    const first = savedPeople()
    expect(first).toEqual([TESS])
    await readSavedPeople(ask, clock + 59_000)
    expect(ask).toHaveBeenCalledTimes(1)
    await readSavedPeople(ask, clock + 60_000)
    expect(ask).toHaveBeenCalledTimes(2)
    expect(savedPeople()).toBe(first)
    await readSavedPeople(ask, clock + 120_000)
    expect(savedPeople()).toEqual([])
  })

  it('keeps what it holds when the service can’t say, and asks again at the next need', async () => {
    const ask = answering([TESS], 503, [])
    await readSavedPeople(ask, clock)
    await readSavedPeople(ask, clock + 60_000)
    expect(savedPeople()).toEqual([TESS])
    await readSavedPeople(ask, clock + 60_001)
    expect(savedPeople()).toEqual([])
  })

  it('is asked for again within the minute once the service has other photos (#828), what is held shown until then', async () => {
    setSavedPeople([TESS])
    const now = (clock += 120_000)
    await readSavedPeople(vi.fn(async () => new Response(JSON.stringify({ people: [TESS] }))), now)
    const newer = { ...TESS, photo: 'f'.repeat(64) }
    const ask = vi.fn(async () => new Response(JSON.stringify({ people: [newer] })))
    await readSavedPeople(ask, now + 1)
    expect(ask).not.toHaveBeenCalled()
    savedPeopleChanged()
    expect(savedPeople()).toEqual([TESS])
    await readSavedPeople(ask, now + 2)
    expect(savedPeople()).toEqual([newer])
    // An answer on its way as contacts are turned off stays unused, though the books changed since.
    let answered = (_: Response) => {}
    savedPeopleChanged()
    const late = readSavedPeople(vi.fn(() => new Promise<Response>(resolve => (answered = resolve))), now + 3)
    forgetSavedPeople()
    savedPeopleChanged()
    answered(new Response(JSON.stringify({ people: [TESS] })))
    await late
    expect(savedPeople()).toEqual([])
  })

  it('is let go of at once as contacts are turned off or an account signed out, an answer on its way too', async () => {
    let answered = (_: Response) => {}
    const slow = vi.fn(() => new Promise<Response>(resolve => (answered = resolve)))
    const service = vi.fn(async (path: RequestInfo | URL) => new Response(JSON.stringify(String(path) === '/api/accounts' ? { accounts: [], canSignIn: true, signIn: null } : { available: true, on: false, failing: false })))
    vi.stubGlobal('fetch', service)
    let turn: ReturnType<typeof useComputerContacts>[1] | undefined
    const Setting = () => ((turn = useComputerContacts()[1]), null)
    render(<Setting />)
    const photo = `/api/pictures/${'e'.repeat(64)}`
    for (const off of [() => suggestContacts('imap:ada@example.net', false), () => signOut('imap:ada@example.net'), () => turn!(false)]) {
      setSavedPeople([TESS])
      // Mail loaded before, naming a photo from them (#481): it goes too, not only when that mail is next loaded.
      replaceThreads([{ ...THREADS[0]!, messages: THREADS[0]!.messages.map(m => ({ ...m, photo })) }])
      const asking = readSavedPeople(slow, (clock += 120_000))
      await off()
      expect(savedPeople()).toEqual([])
      expect(allThreads().flatMap(t => t.messages).filter(m => m.photo)).toEqual([])
      answered(new Response(JSON.stringify({ people: [TESS] })))
      await asking
      expect(savedPeople()).toEqual([])
    }
  })

  it('is let go of too when contacts were turned off but the answer was lost, and kept when that was refused (#561)', async () => {
    let on = true
    let keeps = false
    vi.stubGlobal('fetch', vi.fn(async (_: string, init?: RequestInit) => {
      if (init?.method !== 'PUT') return Response.json({ available: true, on, failing: false })
      if (!keeps) return Response.json({ error: 'No.' }, { status: 500 })
      on = (JSON.parse(String(init.body)) as { on: boolean }).on
      throw new TypeError('Failed to fetch')
    }))
    let now: ReturnType<typeof useComputerContacts> | undefined
    const Setting = () => ((now = useComputerContacts()), null)
    render(<Setting />)
    await waitFor(() => expect(now![0]?.on).toBe(true))
    const photo = `/api/pictures/${'e'.repeat(64)}`
    const photos = () => allThreads().flatMap(t => t.messages).filter(m => m.photo)
    setSavedPeople([TESS])
    replaceThreads([{ ...THREADS[0]!, messages: THREADS[0]!.messages.map(m => ({ ...m, photo })) }])
    const asked = vi.mocked(fetch).mock.calls.length
    expect(await now![1](false)).toBe('No.')
    await waitFor(() => expect(fetch).toHaveBeenCalledTimes(asked + 2))
    await new Promise(done => setTimeout(done))
    expect([now![0]?.on, savedPeople(), photos().length > 0]).toEqual([true, [TESS], true])
    keeps = true
    expect(await now![1](false)).toBe('Mail couldn’t reach its service.')
    await waitFor(() => expect(now![0]?.on).toBe(false))
    expect([savedPeople(), photos()]).toEqual([[], []])
    // Turned on the same way: who is held is asked for again, and the photos there are, an account's, stay.
    setSavedPeople([TESS])
    replaceThreads([{ ...THREADS[0]!, messages: THREADS[0]!.messages.map(m => ({ ...m, photo })) }])
    expect(await now![1](true)).toBe('Mail couldn’t reach its service.')
    await waitFor(() => expect(now![0]?.on).toBe(true))
    expect([savedPeople(), photos().length > 0]).toEqual([[], true])
  })

  it('is kept when the desktop has no contacts to read for now, or says late how they were before they were turned on (#561)', async () => {
    let answer = { available: true, on: false, failing: false }
    let late: Promise<void> | undefined
    vi.stubGlobal('fetch', vi.fn(async (_: string, init?: RequestInit) => {
      if (init?.method === 'PUT') answer = { ...answer, on: true }
      const said = Response.json(answer)
      if (init?.method !== 'PUT') await late
      return said
    }))
    let now: ReturnType<typeof useComputerContacts> | undefined
    const Setting = () => ((now = useComputerContacts()), null)
    render(<Setting />)
    await waitFor(() => expect(now![0]?.on).toBe(false))
    let come = () => {}
    late = new Promise(done => (come = done))
    render(<Setting />)
    expect(await now![1](true)).toBeNull()
    const photo = `/api/pictures/${'e'.repeat(64)}`
    const photos = () => allThreads().flatMap(t => t.messages).filter(m => m.photo)
    setSavedPeople([TESS])
    replaceThreads([{ ...THREADS[0]!, messages: THREADS[0]!.messages.map(m => ({ ...m, photo })) }])
    come()
    await new Promise(done => setTimeout(done))
    expect([now![0]?.on, savedPeople(), photos().length > 0]).toEqual([true, [TESS], true])
    // As the service answers then: `on` false, whatever is kept.
    answer = { available: false, on: false, failing: false }
    render(<Setting />)
    await waitFor(() => expect(now![0]).toBeNull())
    expect([savedPeople(), photos().length > 0]).toEqual([[TESS], true])
  })

  it('gives the photo someone has there, by any of their addresses, only as a picture the service serves (#481)', async () => {
    const { contactPhoto } = await import('./savedPeople')
    setSavedPeople([{ ...TESS, photo: 'd'.repeat(64) }, { name: 'Bo', also: [], addresses: ['bo@example.org'], photo: '../api/send' }, { name: 'Cy', also: [], addresses: ['cy@example.org'] }])
    expect(contactPhoto('tess@home.example')).toBe(`/api/pictures/${'d'.repeat(64)}`)
    expect([contactPhoto('bo@example.org'), contactPhoto('cy@example.org'), contactPhoto('no@example.org')]).toEqual([undefined, undefined, undefined])
  })

  it('knows someone by any of their addresses, the first of several who share one', () => {
    setSavedPeople([TESS, { name: 'Dad', also: [], addresses: ['tess@home.example', 'dad@home.example'] }])
    expect(savedAt('Tess@Home.example')?.name).toBe('Mum')
    expect(savedAt('dad@home.example')?.name).toBe('Dad')
    expect(savedAt('someone@else.example')).toBeUndefined()
  })

  it('names them on the card only when that isn’t the name shown', () => {
    setSavedPeople([TESS])
    expect(savedName('Tess Calder', 'tess@home.example')).toBe('Mum')
    expect(savedName('mum', 'tess@home.example')).toBeNull()
    expect(savedName('Tess Calder', 'someone@else.example')).toBeNull()
  })

  it('says on a sender’s card what the person calls them, once the service has said', async () => {
    vi.stubGlobal('fetch', answering([TESS]))
    vi.spyOn(Date, 'now').mockReturnValue(clock + 1_800_000)
    render(<DeskShell desk={createDesk()}><SenderName id="tess" actions={{ onNewMessage: () => {}, onShowFrom: () => {} }} /></DeskShell>)
    fireEvent.click(screen.getByRole('button', { name: 'Tess Calder' }))
    expect(await screen.findByText('In your contacts as Mum')).toBeTruthy()
    vi.restoreAllMocks()
  })
})
