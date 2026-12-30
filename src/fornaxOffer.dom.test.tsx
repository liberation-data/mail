// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { PopUpButton } from '@liberation-data/desk/react'
import { FornaxOffer, OFFER_AFTER_MS } from './fornaxOffer'
import { NO_INSTALL } from './fornaxInstall'
import type { InstallView } from './fornaxInstall'
import type { ModelsStatus } from './models'

/* The offer to install Fornax4j, once over the mail (#31), against a made-up service. */

const MB = 1024 * 1024
let summaries = true
vi.mock('./accounts', async original => ({ ...(await original<object>()), usePreferences: () => [{ summaries }, async () => null] }))
const offer = { version: '0.5.0', downloadBytes: 120 * MB, diskBytes: 300 * MB, folder: '/home/ada/.local/share/fornax' }
const offered: InstallView = { ...NO_INSTALL, state: 'offered', offer }
const none: ModelsStatus = {
  state: 'not-running', stuck: 'not-installed', version: null, checked: 0,
  roles: [{ role: 'summary', model: 'qwen3-4b', title: 'Qwen3 4B', available: null, loaded: false, bytes: 2400 * MB, download: null, problem: null }],
}
let status: ModelsStatus
let view: InstallView
let asked: string[]
const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
  asked.push(`${init?.method ?? 'GET'} ${url}${typeof init?.body === 'string' ? ` ${init.body}` : ''}`)
  if (init?.method === 'POST') view = { ...offered, state: 'installing', phase: 'downloading', done: 0, total: 120 * MB }
  return Response.json(url.startsWith('/api/models/install') ? view : status)
}) as unknown as typeof fetch
const settle = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const title = () => screen.queryByText('Install Fornax4j?')

beforeEach(() => {
  vi.useFakeTimers()
  localStorage.clear()
  status = none
  view = offered
  asked = []
})
afterEach(() => {
  cleanup()
  document.body.replaceChildren()
  vi.useRealTimers()
})

describe('the offer to install Fornax4j', () => {
  it('comes some seconds after the mail, having asked nothing until then, and once only', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS - 1)
    expect(asked).toEqual([])
    await settle(1)
    expect(title()).toBeTruthy()
    expect(screen.getByText('Mail works without it. You can install it later in Settings › On-device AI.')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Not now' }))
    await settle()
    expect(title()).toBeNull()
    cleanup()
    asked = []
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS * 3)
    expect(title()).toBeNull()
    expect(asked).toEqual([])
  })

  it('isn’t made where one is installed, or none can be, and can come at a later start then', async () => {
    for (const [s, v] of [[{ ...none, stuck: null }, offered], [{ ...none, stuck: 'too-old' as const }, offered], [none, NO_INSTALL], [none, { ...NO_INSTALL, state: 'refused' as const, refusal: 'network' as const }]] as const) {
      status = s
      view = v
      render(<FornaxOffer fetcher={fetcher} />)
      await settle(OFFER_AFTER_MS * 2)
      expect(title()).toBeNull()
      cleanup()
    }
    expect(localStorage.length).toBe(0)
  })

  it('asks no more once there is nothing to offer', async () => {
    for (const [s, v] of [[{ ...none, state: 'running' as const, stuck: null }, offered], [{ ...none, stuck: 'too-old' as const }, offered], [none, NO_INSTALL], [none, { ...offered, state: 'installing' as const }]] as const) {
      status = s
      view = v
      render(<FornaxOffer fetcher={fetcher} />)
      await settle(OFFER_AFTER_MS * 2)
      expect(asked).toContain('GET /api/models')
      asked = []
      await settle(60_000)
      expect(asked).toEqual([])
      cleanup()
    }
    // Fornax4j not looked for yet, as while Mail's service starts: asked again.
    status = { ...none, stuck: null }
    view = offered
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    status = none
    await settle(12_000)
    expect(title()).toBeTruthy()
  })

  it('asks no more once some minutes brought no answer', async () => {
    // Stopped by someone, with no reason why it doesn't run; the service unreachable; the offer's own question failed.
    for (const [s, v] of [[{ ...none, stuck: null }, offered], [null, offered], [none, null]] as const) {
      status = s as ModelsStatus
      view = v as InstallView
      const failing = vi.fn(async (url: string) => (url.startsWith('/api/models/install') ? v : s) ? fetcher(url) : (asked.push(`GET ${url}`), new Response('', { status: 502 }))) as unknown as typeof fetch
      render(<FornaxOffer fetcher={failing} />)
      await settle(OFFER_AFTER_MS)
      await settle(110_000)
      expect(asked.filter(a => a === 'GET /api/models').length).toBeGreaterThan(9)
      await settle(10_000)
      asked = []
      await settle(120_000)
      expect(asked).toEqual([])
      cleanup()
    }
    expect(localStorage.length).toBe(0)
  })

  it('waits while someone types or has something open', async () => {
    const field = document.body.appendChild(document.createElement('input'))
    field.focus()
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS * 2)
    expect(title()).toBeNull()
    field.blur()
    const menu = document.body.appendChild(document.createElement('div'))
    menu.setAttribute('role', 'menu')
    await settle(4000)
    expect(title()).toBeNull()
    menu.remove()
    // A pop-up button's list: it would stay over the sheet.
    const list = render(<PopUpButton label="Kind" value={null} onChange={() => {}} options={[{ value: 'pdf', label: 'PDFs' }]} />)
    fireEvent.click(screen.getByRole('button', { name: /^Kind/ }))
    await settle(8000)
    expect(title()).toBeNull()
    list.unmount()
    await settle(2000)
    expect(title()).toBeTruthy()
  })

  it('stays to say it is installed, and that the model comes next, though Fornax4j already runs', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    fireEvent.click(screen.getByRole('button', { name: 'Install' }))
    await settle()
    status = { ...none, state: 'running', stuck: null }
    view = { ...offered, state: 'installed' }
    await settle(30_000)
    expect(screen.getByText('Fornax4j is installed')).toBeTruthy()
    expect(screen.getByText('Qwen3 4B is downloaded next, once Fornax4j has started. Settings › On-device AI shows how far it is.')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Done' }))
    await settle()
    expect(screen.queryByText('Fornax4j is installed')).toBeNull()
  })

  it('says that summaries are off, where they are', async () => {
    const line = 'Summaries are off until you turn them on in Settings › On-device AI.'
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    expect(screen.queryByText(line)).toBeNull()
    cleanup()
    localStorage.clear()
    summaries = false
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    expect(screen.getByText(line)).toBeTruthy()
    summaries = true
  })

  it('installs with the model, and goes on in the background when closed', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    fireEvent.click(screen.getByRole('button', { name: 'Install' }))
    await settle()
    expect(asked.at(-1)).toBe('POST /api/models/install {"version":"0.5.0","model":true}')
    expect(screen.getByText('Installing Fornax4j')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Continue in the background' }))
    await settle()
    expect(screen.queryByText('Installing Fornax4j')).toBeNull()
    expect(asked.some(a => a.startsWith('DELETE'))).toBe(false)
  })

  it('comes once with two windows open, over the one in front', async () => {
    let front = 1
    render(<><FornaxOffer fetcher={fetcher} inFront={() => front === 1} /><FornaxOffer fetcher={fetcher} inFront={() => front === 2} /></>)
    front = 0
    await settle(OFFER_AFTER_MS * 2)
    expect(title()).toBeNull()
    expect(localStorage.length).toBe(0)
    front = 1
    await settle(2000)
    expect(screen.getAllByText('Install Fornax4j?')).toHaveLength(1)
    fireEvent.click(screen.getByRole('button', { name: 'Not now' }))
    front = 2
    await settle(OFFER_AFTER_MS)
    expect(title()).toBeNull()
  })

  it('waits for the keyboard to rest, so Return or Space for the mail doesn’t answer it', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    for (let n = 0; n < 10; n++) {
      await settle(2000)
      fireEvent.keyDown(document.body, { key: ' ' })
    }
    expect(title()).toBeNull()
    await settle(7000)
    expect(title()).toBeTruthy()
  })

  it('keeps the keyboard in the sheet as its buttons change, and a double-click on Install doesn’t close it', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    const sheet = screen.getByRole('dialog')
    const box = screen.getByRole('checkbox')
    expect(document.activeElement).toBe(box)
    fireEvent.keyDown(box, { key: 'Enter' })
    await settle()
    expect(asked.at(-1)).toMatch(/^POST/)
    expect(document.activeElement).toBe(sheet)
    fireEvent.click(screen.getByRole('button', { name: 'Continue in the background' }), { detail: 2 })
    expect(screen.getByText('Installing Fornax4j')).toBeTruthy()
    screen.getByRole('button', { name: 'Continue in the background' }).focus()
    view = { ...offered, state: 'installed' }
    await settle(500)
    expect(screen.getByRole('button', { name: 'Done' })).toBeTruthy()
    expect(document.activeElement).toBe(sheet)
  })

  it('stays while the service can’t be asked, and once Fornax4j came another way is closed for good', async () => {
    render(<FornaxOffer fetcher={fetcher} />)
    await settle(OFFER_AFTER_MS)
    const answer = status
    status = null as unknown as ModelsStatus
    await settle(10_000)
    expect(title()).toBeTruthy()
    status = { ...none, stuck: null }
    await settle(10_000)
    expect(title()).toBeNull()
    status = answer
    await settle(30_000)
    expect(title()).toBeNull()
  })
})
