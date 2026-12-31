// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { NO_INSTALL, useFornaxInstall } from './fornaxInstall'
import type { Install, InstallView } from './fornaxInstall'
import { FornaxInstallView, installSteps } from './fornaxInstallView'
import { ModelsStatusView } from './modelsView'
import type { ModelsStatus } from './models'

/* The offer to install Fornax4j, and the install as it goes (#31), against a made-up service. */

const MB = 1024 * 1024
const offer = { version: '0.5.0', downloadBytes: 120 * MB, diskBytes: 300 * MB, folder: '/home/ada/.local/share/fornax' }
const offered: InstallView = { ...NO_INSTALL, state: 'offered', offer }
const installing: InstallView = { ...offered, state: 'installing', phase: 'downloading', done: 34 * MB, total: 120 * MB }
const summary = { role: 'summary' as const, model: 'qwen3-4b', title: 'Qwen3 4B', available: null, loaded: false, bytes: 2400 * MB, download: null, problem: null }
const none: ModelsStatus = { state: 'not-running', version: null, roles: [summary], checked: 0 }

let asked: { method: string; body?: unknown }[]
let answers: (InstallView | null)[]
const fetcher = vi.fn(async (_: string, init?: RequestInit) => {
  asked.push({ method: init?.method ?? 'GET', ...(init?.body ? { body: JSON.parse(init.body as string) } : {}) })
  const next = answers.length > 1 ? answers.shift()! : answers[0]
  return next ? Response.json(next) : Response.json({ error: 'no' }, { status: 409 })
}) as unknown as typeof fetch

function Page({ wanted = true }: { wanted?: boolean }) {
  const install = useFornaxInstall(wanted, fetcher, 100)
  return <ModelsStatusView status={none} loaded checking={false} onCheck={() => {}} install={install} />
}
const settle = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const states = (view: InstallView) => installSteps(view).map(s => s.state)

beforeEach(() => {
  vi.useFakeTimers()
  asked = []
  answers = [offered]
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

describe('installing Fornax4j', () => {
  it('is offered with what it is, its size and where it goes, and asked for once', async () => {
    render(<Page />)
    await settle(1000)
    expect(screen.getByText('Fornax4j isn’t installed')).toBeTruthy()
    expect(screen.getByText('Fornax4j 0.5.0: 120.0 MB to download, 300.0 MB on disk.')).toBeTruthy()
    expect(screen.getByText(offer.folder)).toBeTruthy()
    expect(screen.queryByText('Not now')).toBeNull()
    expect(asked).toEqual([{ method: 'GET' }])
  })

  it('goes on in steps as the service says, and can be cancelled', async () => {
    render(<Page />)
    await settle()
    answers = [installing]
    fireEvent.click(screen.getByText('Install'))
    await settle()
    expect(asked.at(-1)).toEqual({ method: 'POST', body: { version: '0.5.0', model: true } })
    expect(screen.getByText('34.0 MB of 120.0 MB')).toBeTruthy()
    answers = [{ ...installing, phase: 'verifying' }]
    await settle(100)
    expect(screen.getByText('Checking that it comes from Fornax4j…')).toBeTruthy()
    answers = [offered]
    fireEvent.click(screen.getByText('Cancel'))
    await settle()
    expect(asked.at(-1)).toEqual({ method: 'DELETE' })
    expect(screen.getByText('Install')).toBeTruthy()
    const before = asked.length
    await settle(1000)
    expect(asked).toHaveLength(before)
  })

  it('has the model for summaries ticked, with how much it all is, and leaves it out when that is taken off', async () => {
    render(<Page />)
    await settle()
    const box = screen.getByRole('checkbox', { name: 'Also download Qwen3 4B, 2.3 GB, for summaries' }) as HTMLInputElement
    expect(box.checked).toBe(true)
    expect(screen.getByText('About 2.5 GB to download in all.')).toBeTruthy()
    fireEvent.click(box)
    expect(screen.queryByText(/in all/)).toBeNull()
    fireEvent.click(screen.getByText('Install'))
    await settle()
    expect(asked.at(-1)).toEqual({ method: 'POST', body: { version: '0.5.0', model: false } })
  })

  it('one not on offer any more is looked for again', async () => {
    render(<Page />)
    await settle()
    answers = [null, { ...offered, offer: { ...offer, version: '0.5.1' } }]
    fireEvent.click(screen.getByText('Install'))
    await settle()
    expect(asked.map(a => a.method)).toEqual(['GET', 'POST', 'GET'])
    expect(screen.getByText(/Fornax4j 0\.5\.1/)).toBeTruthy()
  })

  it('that fails says why at its step, and is tried again', async () => {
    answers = [{ ...offered, state: 'refused', refusal: 'not-genuine' }]
    render(<Page />)
    await settle()
    expect(screen.getByText('This download isn’t the one Fornax4j published, so it wasn’t installed.')).toBeTruthy()
    expect(screen.getByText('Nothing was installed.')).toBeTruthy()
    answers = [installing]
    fireEvent.click(screen.getByRole('button', { name: /try again/i }))
    await settle()
    expect(asked.at(-1)?.method).toBe('POST')
  })

  it('begun without the model, here or in another window, is shown and tried again without it', async () => {
    answers = [{ ...installing, model: false }]
    render(<Page />)
    await settle()
    expect(screen.queryByText(/downloaded next/)).toBeNull()
    answers = [{ ...offered, state: 'refused', refusal: 'network', model: false }]
    await settle(100)
    fireEvent.click(screen.getByRole('button', { name: /try again/i }))
    await settle()
    expect(asked.at(-1)).toEqual({ method: 'POST', body: { version: '0.5.0', model: false } })
  })

  it('once installed, says how Fornax4j is and starts it, as soon as that is known', async () => {
    const install = { view: { ...offered, state: 'installed' as const }, install: () => {}, cancel: () => {} }
    const page = (stuck: ModelsStatus['stuck']) => <ModelsStatusView status={{ ...none, stuck }} loaded checking={false} onCheck={() => {}} install={install} />
    const { rerender } = render(page('not-installed'))
    expect(screen.getByText('Fornax4j is installed')).toBeTruthy()
    rerender(page('not-started'))
    expect(screen.queryByText('Fornax4j is installed')).toBeNull()
    expect(screen.getByRole('button', { name: 'Start Fornax4j' })).toBeTruthy()
  })

  it('keeps the keyboard in it as its button goes, and a double-click presses once', async () => {
    render(<Page />)
    await settle()
    answers = [installing]
    screen.getByText('Install').focus()
    fireEvent.click(screen.getByText('Install'), { detail: 1 })
    await settle()
    expect(document.activeElement).toBe(screen.getByRole('group', { name: 'Installing Fornax4j' }))
    fireEvent.click(screen.getByText('Cancel'), { detail: 2 })
    await settle()
    expect(asked.some(a => a.method === 'DELETE')).toBe(false)
  })

  it('takes no focus back that had left it before its button went', async () => {
    answers = [installing]
    render(<Page />)
    await settle()
    screen.getByText('Cancel').focus()
    screen.getByText('Cancel').blur()
    answers = [offered]
    await settle(100)
    expect(screen.getByText('Install')).toBeTruthy()
    expect(document.activeElement).toBe(document.body)
  })

  it('shows how far it is with a service slower to answer than it is asked', async () => {
    let view = installing
    const slow = vi.fn(async () => {
      const now = view
      await new Promise(done => setTimeout(done, 250))
      return Response.json(now)
    }) as unknown as typeof fetch
    function Slow() {
      return <ModelsStatusView status={none} loaded checking={false} onCheck={() => {}} install={useFornaxInstall(true, slow, 100)} />
    }
    render(<Slow />)
    await settle(300)
    view = { ...installing, phase: 'verifying' }
    await settle(2000)
    expect(screen.getByText('Checking that it comes from Fornax4j…')).toBeTruthy()
  })

  it('has each step as it stands', () => {
    expect(states(installing)).toEqual(['working', 'waiting', 'waiting'])
    expect(states({ ...installing, phase: 'switching' })).toEqual(['done', 'done', 'working'])
    expect(states({ ...offered, state: 'installed' })).toEqual(['done', 'done', 'done'])
    expect(states({ ...offered, state: 'refused', refusal: 'no-space' })).toEqual(['done', 'done', 'failed'])
    expect(installSteps({ ...offered, state: 'refused', refusal: 'no-space' })[2]!.error).toBe('Needs 300.0 MB free in /home/ada/.local/share/fornax. Make room there.')
  })

  it('with nothing to offer, says how to start Fornax4j, as before', async () => {
    for (const view of [NO_INSTALL, { ...NO_INSTALL, state: 'refused' as const, refusal: 'network' as const }, null]) {
      answers = [view]
      render(<Page />)
      await settle()
      expect(screen.getByText('Fornax4j isn’t running')).toBeTruthy()
      cleanup()
    }
  })

  it('where Mail can install none, Settings is as it is without this', () => {
    const status: ModelsStatus = { ...none, stuck: 'not-installed' }
    const page = (install?: Install) => {
      const { container } = render(<ModelsStatusView status={status} loaded checking={false} onCheck={() => {}} install={install} />)
      // The ids React makes for the sections' headings differ from one render to the next.
      const html = container.innerHTML.replace(/_r_\w+_/g, 'id')
      cleanup()
      return html
    }
    const with_ = page({ view: NO_INSTALL, install: () => {}, cancel: () => {} })
    expect(with_).toBe(page())
    expect(with_).toContain('fornax4j.org')
    expect(with_).not.toMatch(/>Install</)
  })

  it('isn’t asked about when not wanted', async () => {
    render(<Page wanted={false} />)
    await settle(1000)
    expect(asked).toEqual([])
  })
})
