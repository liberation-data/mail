import { describe, expect, it, vi } from 'vitest'
import { renderToStaticMarkup } from 'react-dom/server'
import { ModelsStatusView } from './modelsView'
import { fetchModels, modelName, roleState } from './models'
import type { ModelsStatus, RoleStatus } from './models'

const role = (r: string, model: string, title: string | null, available: boolean | null, loaded = false): RoleStatus => ({ role: r, model, title, available, loaded })

const running: ModelsStatus = {
  state: 'running',
  version: '0.4.5',
  checked: 1,
  roles: [
    role('understand', 'qwen3-4b', 'Qwen3 4B Instruct 2507', true, true),
    role('summary', 'qwen3-4b', 'Qwen3 4B Instruct 2507', true, true),
    role('draft', 'qwen3-4b', 'Qwen3 4B Instruct 2507', true, true),
    role('embed', 'qwen3-embedding-0.6b', 'Qwen3 Embedding 0.6B', true),
    role('vision', 'qwen3-vl-4b', null, false),
  ],
}
const notRunning: ModelsStatus = {
  state: 'not-running',
  version: null,
  checked: 1,
  roles: running.roles.map(r => ({ ...r, available: null, loaded: false })),
}

/** The page as HTML, its text with tags dropped. */
const render = (status: ModelsStatus | null, opts: { loaded?: boolean; checking?: boolean } = {}) => {
  const html = renderToStaticMarkup(<ModelsStatusView status={status} loaded={opts.loaded ?? true} checking={opts.checking ?? false} onCheck={() => {}} />)
  return { html, text: html.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ') }
}

describe('Settings › On-device AI', () => {
  it('names each role’s model, with its state, when Fornax4j is running', () => {
    const { text, html } = render(running)
    expect(text).toContain('Fornax4j 0.4.5 is running on this computer')
    expect(text).toContain('Understanding searches Qwen3 4B Instruct 2507 Loaded')
    expect(text).toContain('Summaries Qwen3 4B Instruct 2507 Loaded')
    expect(text).toContain('Drafting replies Qwen3 4B Instruct 2507 Loaded')
    expect(text).toContain('Matching by meaning Qwen3 Embedding 0.6B Ready')
    // No title from Fornax4j: the id.
    expect(text).toContain('Describing pictures qwen3-vl-4b Not downloaded')
    // What to do about it.
    expect(text).toContain('fornax pull qwen3-vl-4b')
    expect(text).toContain('Models window')
    expect(html).not.toContain('Check again')
  })

  it('says how to start Fornax4j when it isn’t running, with a way to look again', () => {
    const { text, html } = render(notRunning)
    expect(text).toContain('Fornax4j isn’t running')
    expect(text).toContain('Open Fornax4j Studio')
    expect(text).toContain('Settings › Other apps › Let other apps use these models (it applies when Studio next starts)')
    expect(text).toContain('fornax server')
    expect(html).toContain('Check again')
    // The models are still named, with no state.
    expect(text).toContain('Summaries Qwen3 4B Instruct 2507')
    expect(text).not.toContain('Ready')
    expect(text).not.toContain('Not downloaded')
    expect(text).not.toContain('fornax pull')
  })

  it('says when Mail needs an update, and when its service can’t be reached', () => {
    const update = render({ ...notRunning, state: 'needs-update' })
    expect(update.text).toContain('Update Liberation Mail')
    // Looking again can't help: Mail itself needs the update.
    expect(update.html).not.toContain('Check again')
    const none = render(null)
    expect(none.text).toContain('couldn’t reach its service')
    expect(none.html).toContain('Check again')
    expect(render(null, { loaded: false }).text).toContain('Asking the Mail service')
  })

  it('shows a check under way', () => {
    const { html } = render(notRunning, { checking: true })
    expect(html).toContain('Checking…')
    expect(html).toMatch(/<button[^>]*disabled/)
  })

  it('never shows an address or a key', () => {
    for (const s of [running, notRunning]) {
      const { html } = render(s)
      expect(html).not.toMatch(/127\.0\.0\.1|localhost|http:|Bearer/)
    }
  })
})

describe('models', () => {
  it('asks the service, looking again only when asked to', async () => {
    const fetcher = vi.fn(async (url: string) => new Response(JSON.stringify(running), { status: 200 }))
    expect(await fetchModels(false, fetcher as unknown as typeof fetch)).toEqual(running)
    expect(await fetchModels(true, fetcher as unknown as typeof fetch)).toEqual(running)
    expect(fetcher.mock.calls.map(c => c[0])).toEqual(['/api/models', '/api/models?check=1'])
  })

  it('gives null when the service can’t say', async () => {
    expect(await fetchModels(false, (async () => new Response('{}', { status: 404 })) as unknown as typeof fetch)).toBeNull()
    expect(await fetchModels(false, (async () => Promise.reject(new Error('down'))) as unknown as typeof fetch)).toBeNull()
  })

  it('names a model by its title, else its id, and its state in words', () => {
    expect(modelName({ model: 'qwen3-4b', title: null })).toBe('qwen3-4b')
    expect(modelName({ model: 'qwen3-4b', title: 'Qwen3 4B' })).toBe('Qwen3 4B')
    expect(roleState({ available: null, loaded: false })).toBeNull()
    expect(roleState({ available: false, loaded: false })).toBe('Not downloaded')
    expect(roleState({ available: true, loaded: false })).toBe('Ready')
    expect(roleState({ available: true, loaded: true })).toBe('Loaded')
  })
})
