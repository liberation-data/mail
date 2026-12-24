// @vitest-environment happy-dom
import { createDesk } from '@liberation-data/desk'
import { cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import type { SavedPerson } from './savedPeople'

vi.mock('./source', async original => ({ ...(await original<typeof import('./source')>()), SOURCE: 'service' }))

const { readSavedPeople, savedAt, savedPeople, setSavedPeople } = await import('./savedPeople')
const { savedName, SenderName } = await import('./senderCard')
const { DeskShell } = await import('@liberation-data/desk/react')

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
    setSavedPeople([])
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
