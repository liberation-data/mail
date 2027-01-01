import { readdirSync, readFileSync } from 'node:fs'
import { describe, expect, it, vi } from 'vitest'
import type { ReactNode } from 'react'
import { renderToStaticMarkup } from 'react-dom/server'
import { ModelsStatusView } from './modelsView'
import { fetchModels, jobModelName, modelName, ROLE_MODELS, roleState } from './models'
import type { ModelJob, ModelsStatus, RoleStatus } from './models'

const role = (r: ModelJob, model: string, title: string | null, available: boolean | null, loaded = false): RoleStatus => ({ role: r, model, title, available, loaded })

const running: ModelsStatus = {
  state: 'running',
  version: '0.4.5',
  checked: 1,
  roles: [
    role('understand', 'qwen3-4b', 'Qwen3-4B-Instruct-2507', true, true),
    role('summary', 'qwen3-4b', 'Qwen3-4B-Instruct-2507', true, true),
    role('draft', 'qwen3-4b', 'Qwen3-4B-Instruct-2507', true, true),
    role('embed', 'qwen3-embedding-0.6b', 'Qwen3 Embedding 0.6b', true),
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
const render = (status: ModelsStatus | null, opts: { loaded?: boolean; checking?: boolean; jobs?: readonly ModelJob[]; switches?: ReactNode; actions?: ReactNode; fornaxActions?: ReactNode } = {}) => {
  const settings = opts.switches ? { summary: { setting: opts.switches, ...(opts.actions ? { actions: opts.actions } : {}) } } : undefined
  const html = renderToStaticMarkup(
    <ModelsStatusView status={status} loaded={opts.loaded ?? true} checking={opts.checking ?? false} onCheck={() => {}} {...(settings ? { settings } : {})} {...(opts.fornaxActions ? { fornaxActions: opts.fornaxActions } : {})} {...(opts.jobs ? { jobs: new Set(opts.jobs) } : {})} />,
  )
  return { html, text: html.replace(/<[^>]+>/g, ' ').replace(/\s+/g, ' ') }
}

/** The words of the first code block, as copied: its highlighting's tags left out. */
const code = (html: string): string | undefined => html.match(/<code[^>]*>(.*?)<\/code>/s)?.[1]?.replace(/<[^>]+>/g, '')

describe('Settings › On-device AI', () => {
  it('names each role’s model, with its state, when Fornax4j is running, in sections with headings (#782)', () => {
    const { text, html } = render(running)
    // Where Mail's AI runs, said once on the page.
    expect(text).toContain('Fornax4j Fornax4j 0.4.5 is running. Mail’s AI runs on this computer, and your mail isn’t sent anywhere to be read. Summaries Model Qwen3 4B Loaded Planned Mail doesn’t use these yet. Understanding searches')
    expect(text.match(/on this computer/g)).toHaveLength(1)
    expect([...html.matchAll(/<h3[^>]*>([^<]*)<\/h3>/g)].map(m => m[1])).toEqual(['Fornax4j', 'Summaries', 'Planned'])
    // Named as people say them (models.json), not by Fornax4j's titles from the files.
    expect(text).toContain('Understanding searches Qwen3 4B Loaded')
    expect(text).toContain('Drafting replies Qwen3 4B Loaded')
    expect(text).toContain('Matching by meaning Qwen3-Embedding 0.6B Ready')
    expect(text).toContain('Describing pictures Qwen3-VL 4B Not downloaded')
    expect(text).not.toContain('Instruct')
    // Nothing to download for work Mail doesn't do yet.
    expect(text).not.toContain('fornax pull')
    expect(html).not.toMatch(/models-state bad/)
    expect(html).not.toContain('Check again')
    expect(text).not.toContain('Mail started it')
  })

  it('once Mail uses some, says which, and how to download one of those that is missing', () => {
    const { text, html } = render(running, { jobs: ['draft', 'vision'] })
    expect(html).toMatch(/models-state bad/)
    // A section for each job Mail's models do, in Settings' order, then Planned.
    expect(text).toContain('sent anywhere to be read. Drafting replies Model Qwen3 4B Loaded Describing pictures Model Qwen3-VL 4B Not downloaded')
    expect(text).toContain('Planned Mail doesn’t use these yet. Understanding searches')
    // Its download in its own section.
    expect(text).toMatch(/Describing pictures Model Qwen3-VL 4B Not downloaded To download Qwen3-VL 4B[^]*Planned/)
    expect(text).toContain('fornax pull qwen3-vl-4b')
    expect(text).toContain('Models window')
    expect(render(running, { jobs: ['draft'] }).text).not.toContain('fornax pull')
    expect(render(notRunning, { jobs: ['draft'] }).text).toContain('Mail’s AI runs on Fornax4j, on this computer. Mail works')
  })

  it('downloads a model Mail uses that isn’t here, and says how far it is or why it failed (#687)', () => {
    const at = (more: Partial<RoleStatus>, model = 'qwen3-4b') =>
      render({ ...running, roles: running.roles.map(r => (r.role === 'summary' ? { ...r, model, available: false, loaded: false, bytes: 2_497_281_120, download: null, problem: null, ...more } : r)) })
    const missing = at({})
    expect(missing.text).toContain('Mail needs Qwen3 4B, 2.3 GB to download. Fornax4j keeps it for your other apps too.')
    expect(missing.html).toContain('Download</button>')
    expect(missing.text).not.toMatch(/terminal|fornax pull|Studio/)
    expect(at({ bytes: null }).text).toContain('Mail needs Qwen3 4B. Fornax4j keeps it')
    const begun = at({ download: { done: null, total: null } })
    expect(begun.text).toContain('Downloading Qwen3 4B…')
    expect(begun.text).toContain('Summaries Model Qwen3 4B Downloading')
    expect(begun.html).not.toContain('<progress')
    expect(begun.html).not.toMatch(/models-state bad/)
    const half = at({ download: { done: 1_063_256_064, total: 2_497_281_120 } })
    expect(half.text).toContain('Downloading Qwen3 4B: 1014.0 MB of 2.3 GB')
    expect(half.html).toMatch(/<progress[^>]*aria-label="Downloading Qwen3 4B"[^>]*value="1063256064"/)
    expect(half.html).toContain('Cancel</button>')
    for (const [problem, words] of [['network', 'Check your internet connection.'], ['no-space', 'it needs 2.3 GB. Make room'], ['not-genuine', 'isn’t the file that was published'], ['failed', 'Qwen3 4B couldn’t be downloaded.']] as const) {
      const failed = at({ problem })
      expect(failed.text).toContain(words)
      expect(failed.html).toContain('Try again</button>')
    }
    // A Fornax4j that downloads for nobody, and a service from before: by hand, as before.
    for (const by of [at({ problem: 'off' }), at({ problem: undefined })]) {
      expect(by.text).toContain('fornax pull qwen3-4b')
      expect(by.html).not.toContain('Download</button>')
    }
  })

  it('says when Mail started Fornax4j, that it keeps running after Mail quits, and how to stop it without Studio (#782)', () => {
    const started = render({ ...running, startedByMail: true })
    expect(started.text).toContain(
      'your mail isn’t sent anywhere to be read. Mail started it, and it keeps running for your other apps after you quit Mail. To stop it, use Fornax4j Studio if you have it, or run this in a terminal.',
    )
    expect(started.text).toContain('fornax server stop')
    expect(render(running).text).not.toContain('fornax server stop')
  })

  it('puts what acts on Fornax4j, and on a job, on its section’s title line', () => {
    const { html } = render(running, { switches: <p>The summaries switch</p>, actions: <button>Write summaries again</button>, fornaxActions: <button>Restart</button> })
    expect(html).toMatch(/<h3[^>]*>Fornax4j<\/h3><div class="desk-section-actions"><button>Restart<\/button>/)
    expect(html).toMatch(/<h3[^>]*>Summaries<\/h3><div class="desk-section-actions"><button>Write summaries again<\/button>/)
  })

  it('starts Fornax4j when it isn’t running', () => {
    const { text, html } = render(notRunning)
    expect(text).toContain('Fornax4j isn’t running')
    expect(text).toContain('Mail’s AI runs on Fornax4j, on this computer. Mail works without it, but writes no summaries.')
    // Mail starts it, whatever Studio's settings say, and nobody is sent to a terminal.
    expect(html).toContain('Start Fornax4j</button>')
    expect(text).not.toMatch(/Studio|terminal|fornax server|Check again/)
    // The models are still named, with no state.
    expect(text).toContain('Summaries Model Qwen3 4B')
    expect(text).not.toContain('Ready')
    expect(text).not.toContain('Not downloaded')
    expect(text).not.toContain('fornax pull')
  })

  it('says which it is when Mail can’t start Fornax4j, and what to do (#31)', () => {
    const at = (stuck: ModelsStatus['stuck'], more: Partial<ModelsStatus> = {}) => render({ ...notRunning, stuck, ...more })
    const missing = at('not-installed')
    expect(missing.text).toContain('Fornax4j isn’t installed')
    expect(missing.text).toContain('Mail starts it by itself once it is installed.')
    expect(missing.html).toContain('href="https://fornax4j.org/" target="_blank"')
    expect(missing.html).toContain('Check again</button>')
    expect(missing.html).not.toContain('Start Fornax4j</button>')
    const old = at('too-old', { needs: '0.4.11' })
    expect(old.text).toContain('The Fornax4j installed is too old for Mail to start')
    expect(old.text).toContain('Mail needs 0.4.11 or newer. Update Fornax4j the way you installed it.')
    expect(old.html).toContain('Check again</button>')
    // One running: both versions.
    const runs = at('too-old', { needs: '0.4.11', version: '0.4.10' })
    expect(runs.text).toContain('Fornax4j 0.4.10 is too old for Mail')
    expect(runs.text).toContain('Mail needs 0.4.11 or newer.')
    expect(runs.text).toContain('then restart it')
    // A later one installed: a restart is all it needs, offered in place of Check again (#752).
    const restart = at('too-old', { needs: '0.4.11', version: '0.4.10', installed: '0.4.11', restart: true })
    expect(restart.text).toContain('Fornax4j 0.4.10 is too old for Mail')
    expect(restart.text).toContain('Fornax4j 0.4.11 is installed, but the one running is 0.4.10. Restart it to use the new one.')
    expect(restart.text).not.toMatch(/Update Fornax4j|not running|isn’t running/)
    expect(restart.html).toContain('Restart Fornax4j…</button>')
    expect(restart.html).not.toContain('Check again</button>')
    // Running, Mail's, and just older than the one installed: offered too.
    const older = render({ ...running, installed: '0.4.12', restart: true })
    expect(older.text).toContain('Fornax4j 0.4.12 is installed, but the one running is 0.4.5.')
    expect(render(running).html).not.toContain('Restart Fornax4j')
    const waiting = at('not-started')
    expect(waiting.text).toContain('Fornax4j hasn’t started')
    expect(waiting.html).toContain('Start Fornax4j</button>')
    const windows = at('not-here')
    expect(windows.text).toContain('Mail can’t start it on Windows yet.')
    expect(code(windows.html)).toBe('fornax server')
    expect(windows.html).toContain('Check again</button>')
  })

  it('says where Fornax4j’s fornax command is when no install record names it, to update Studio, and else to start it by that path (#805)', () => {
    const { text, html } = render({ ...notRunning, stuck: 'all-users', launcher: '/usr/local/bin/fornax' })
    expect(text).toContain('Fornax4j isn’t running')
    expect(text).toContain('Fornax4j’s fornax command is at /usr/local/bin/fornax, from an older Fornax4j Studio, so Mail can’t start it. Update Fornax4j Studio, and Mail starts it by itself. Until then, start it in a terminal, and Mail finds it:')
    // By the launcher's own path, as fornax-api never looks on PATH.
    expect(code(html)).toBe('/usr/local/bin/fornax server')
    expect(text).not.toMatch(/isn’t installed|fornax4j\.org|all users/)
    expect(html).toContain('Check again</button>')
    expect(html).not.toContain('Start Fornax4j</button>')
  })

  it('says Fornax4j Studio has moved, where it was, and to open it once, with no command to run (#805)', () => {
    const { text, html } = render({ ...notRunning, stuck: 'install-moved', app: '/Applications/Fornax4j Studio.app' })
    expect(text).toContain('Fornax4j Studio has moved')
    expect(text).toContain('Fornax4j Studio has moved or been removed since it was last opened (it was at /Applications/Fornax4j Studio.app), so Mail can’t start Fornax4j. Open Fornax4j Studio once, where it is now, and Mail starts Fornax4j by itself. If you removed it, you can get it again at')
    // No terminal command, no install offer, no Start button: opening Studio is the fix, or getting it again where it is gone.
    expect(html).not.toContain('<code')
    expect(html).toContain('href="https://fornax4j.org/"')
    expect(text).not.toMatch(/isn’t installed|terminal/)
    expect(html).toContain('Check again</button>')
    expect(html).not.toContain('Start Fornax4j</button>')
    // Where the service doesn't say where it was: the same, without it.
    expect(render({ ...notRunning, stuck: 'install-moved' }).text).toContain('since it was last opened, so Mail can’t start Fornax4j.')
  })

  it('offers a model several jobs share once, in the first of their sections (#782)', () => {
    const status = { ...running, roles: running.roles.map(r => (r.model === 'qwen3-4b' ? { ...r, available: false, loaded: false } : r)) }
    const { text } = render(status, { jobs: ['summary', 'draft'] })
    expect(text.match(/fornax pull qwen3-4b/g)).toHaveLength(1)
    expect(text).toMatch(/Summaries Model Qwen3 4B Not downloaded To download Qwen3 4B[^]*fornax pull qwen3-4b[^]*Drafting replies Model Qwen3 4B Not downloaded/)
  })

  it('shows the switches for what the models do just above the models, whether or not Fornax4j is running (#719)', () => {
    const switches = <p>The summaries switch</p>
    for (const s of [running, notRunning]) {
      expect(render(s, { switches }).text).toContain('Summaries The summaries switch Model Qwen3 4B')
      expect(render(s).text).not.toContain('The summaries switch')
    }
    // Nothing found of the service: no switch.
    expect(render(null, { switches }).text).not.toContain('The summaries switch')
  })

  it('is the only home Mail names for the summaries switch: nothing says it is in Reading (#719)', () => {
    // The app, the docs, the service's KDoc and log lines, and the desktop shell: everything but tests and what is built.
    const root = new URL('..', import.meta.url)
    const files = ['src', 'docs', 'service/src/main', 'electron'].flatMap(d =>
      (readdirSync(new URL(d, root), { recursive: true }) as string[])
        .filter(f => /\.(tsx?|[cm]?js|kt|md)$/.test(f) && !/(^|\/)(build|resources|ui|node_modules)\//.test(f) && !/\.test\.|(^|\/)e2e/.test(f))
        .map(f => `${d}/${f}`),
    )
    for (const f of [...files, 'README.md']) {
      // A sentence about summaries naming Reading as their home; Settings › Reading › Download attachments is another setting.
      const sentences = readFileSync(new URL(f, root), 'utf8').split(/\n|(?<=\.)\s+/).filter(s => /summar/i.test(s))
      for (const s of sentences) expect(s, f).not.toMatch(/Settings › Reading(?! › (?!Summar))/)
    }
    expect(files).toContain('service/src/main/kotlin/org/liberationdata/mail/summaries/Summaries.kt')
    expect(files).toContain('docs/ARCHITECTURE.md')
  })

  it('says when Mail needs an update, and when its service can’t be reached', () => {
    const update = render({ ...notRunning, state: 'needs-update' })
    expect(update.text).toContain('Update Liberation Mail to use its models.')
    // Where Mail's AI runs, said once here too (#782).
    expect(update.text.match(/on this computer/g)).toHaveLength(1)
    // Looking again can't help: Mail itself needs the update.
    expect(update.html).not.toContain('Check again')
    const none = render(null)
    expect(none.text).toContain('couldn’t reach its service')
    expect(none.html).toContain('Check again')
    expect(render(null, { loaded: false }).text).toContain('Asking the Mail service')
  })

  it('shows a check under way', () => {
    const { html } = render(notRunning, { checking: true })
    expect(html).toContain('Starting…')
    expect(render({ ...notRunning, stuck: 'not-installed' }, { checking: true }).html).toContain('Checking…')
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
    expect(fetcher.mock.calls.map(c => c[0])).toEqual(['/api/models', '/api/models/check'])
    // Check again may start Fornax4j: a POST, which the app sends with its secret, never a GET a web page could make.
    expect((fetcher.mock.calls[1] as unknown[])[1]).toEqual({ method: 'POST' })
  })

  it('gives null when the service can’t say', async () => {
    expect(await fetchModels(false, (async () => new Response('{}', { status: 404 })) as unknown as typeof fetch)).toBeNull()
    expect(await fetchModels(false, (async () => Promise.reject(new Error('down'))) as unknown as typeof fetch)).toBeNull()
  })

  it('names a model as people say it, else by its title, else its id, and its state in words', () => {
    // models.json's names, the service's too, over Fornax4j's titles from the model's file.
    expect(modelName({ model: 'qwen3-vl-4b', title: 'Qwen3Vl 4b Instruct' })).toBe('Qwen3-VL 4B')
    expect(modelName({ model: 'gemma4-e4b-q4', title: 'gemma-4-E4B-it' })).toBe('Gemma 4 E4B')
    expect(modelName({ model: 'QWEN3-4B', title: null })).toBe('Qwen3 4B')
    expect(modelName({ model: 'qwen3-8b', title: null })).toBe('qwen3-8b')
    expect(modelName({ model: 'qwen3-8b', title: 'Qwen3 8B' })).toBe('Qwen3 8B')
    // The made-up mailbox names the same models, from the same list.
    expect(jobModelName('summary')).toBe('Gemma 4 E4B')
    expect(jobModelName('quiet')).toBe(modelName({ model: ROLE_MODELS.understand, title: null }))
    expect(roleState({ available: null, loaded: false })).toBeNull()
    expect(roleState({ available: false, loaded: false })).toBe('Not downloaded')
    expect(roleState({ available: true, loaded: false })).toBe('Ready')
    expect(roleState({ available: true, loaded: true })).toBe('Loaded')
  })
})
