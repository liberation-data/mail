// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { FornaxOffer, OFFER_AFTER_MS } from './fornaxOffer'
import { NO_INSTALL } from './fornaxInstall'
import type { InstallView } from './fornaxInstall'
import type { ModelsStatus } from './models'

/* The offer to install Fornax4j, once over the mail (#31), against a made-up service. */

const MB = 1024 * 1024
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
    expect(screen.getByText('Qwen3 4B is downloaded next. Settings › On-device AI shows how far it is.')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Done' }))
    await settle()
    expect(screen.queryByText('Fornax4j is installed')).toBeNull()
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
})
