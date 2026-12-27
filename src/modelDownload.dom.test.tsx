// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { ModelsStatusView } from './modelsView'
import { useModelsStatus } from './models'
import type { ModelsStatus, RoleStatus } from './models'

/* Settings' Download, against a made-up service (#687). */

const role = (more: Partial<RoleStatus> = {}): ModelsStatus => ({
  state: 'running', version: '0.4.9', checked: 0,
  roles: [{ role: 'summary', model: 'qwen3-4b', title: 'Qwen3 4B', available: false, loaded: false, bytes: 1000, download: null, problem: null, ...more }],
})
const at = (done: number) => role({ download: { done, total: 1000 } })

let now: ModelsStatus
let asked: string[]
/** Set to hold the answer to the next look back. */
let held: ((s: ModelsStatus) => void)[] | null
const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
  asked.push(`${init?.method ?? 'GET'} ${url}`)
  if (held && !init?.method) return Response.json(await new Promise<ModelsStatus>(answer => held!.push(answer)))
  if (init?.method === 'POST') now = at(0)
  if (init?.method === 'DELETE') now = role()
  return Response.json(now)
}) as unknown as typeof fetch

function Page() {
  const { status, loaded, checking, check, download } = useModelsStatus(fetcher)
  return <ModelsStatusView status={status} loaded={loaded} checking={checking} onCheck={check} onDownload={download} />
}
const settle = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))

beforeEach(() => {
  vi.useFakeTimers()
  now = role()
  asked = []
  held = null
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

describe('downloading a model', () => {
  it('begins when pressed, is followed each second while it runs, and stops being once it is here', async () => {
    render(<Page />)
    await settle()
    expect(asked).toEqual(['GET /api/models'])
    fireEvent.click(screen.getByRole('button', { name: 'Download' }))
    await settle()
    expect(asked.at(-1)).toBe('POST /api/models/download/summary')
    now = at(400)
    await settle(1000)
    expect(asked.at(-1)).toBe('GET /api/models?check=1')
    expect((screen.getByRole('progressbar') as HTMLProgressElement).value).toBe(400)
    now = role({ available: true, download: null })
    await settle(1000)
    expect(screen.queryByRole('progressbar')).toBeNull()
    expect(screen.queryByRole('button')).toBeNull()
    asked = []
    await settle(9000)
    expect(asked.filter(a => a.includes('check'))).toEqual([])
  })

  it('is shown as it is when Settings opens again, and stops on Cancel', async () => {
    now = at(300)
    render(<Page />)
    await settle()
    expect(screen.getByText(/300 B of 1000 B/)).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    await settle()
    expect(asked).toContain('DELETE /api/models/download/summary')
    expect(screen.getByRole('button', { name: 'Download' })).toBeTruthy()
  })

  it('lets go of an answer to a look from before the press', async () => {
    render(<Page />)
    await settle()
    held = []
    await settle(10_000)
    fireEvent.click(screen.getByRole('button', { name: 'Download' }))
    await settle()
    expect(screen.getByRole('progressbar')).toBeTruthy()
    const late = held
    held = null
    late[0]!(role())
    await settle()
    expect(screen.getByRole('progressbar')).toBeTruthy()
  })
})
