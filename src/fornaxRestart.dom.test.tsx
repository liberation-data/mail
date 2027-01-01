// @vitest-environment happy-dom
import { act, cleanup, fireEvent, render, screen } from '@testing-library/react'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { RestartButton, RestartNote, checked, shown } from './fornaxRestart'
import type { RestartView } from './fornaxRestart'
import type { ModelsStatus } from './models'

/* Restart Fornax4j to use the one installed (#752), against a made-up service: nothing real is stopped or started. */

const base: RestartView = { state: 'offered', running: '0.4.10', installed: '0.4.11', loaded: ['Gemma 4 E4B'], downloading: [], working: 2, failed: null, pid: null, process: null, unit: null }
const old: ModelsStatus = { state: 'not-running', stuck: 'too-old', needs: '0.4.11', version: '0.4.10', installed: '0.4.11', restart: true, checked: 0, roles: [] }
let view: RestartView
/** What the service gives each look while a restart goes, in turn; then what the POST began with, ended. */
let then: RestartView[]
let status: ModelsStatus
let asked: string[]
const fetcher = vi.fn(async (url: string, init?: RequestInit) => {
  const method = init?.method ?? 'GET'
  asked.push(`${method} ${url}`)
  if (url === '/api/models/check') return status ? Response.json(status) : new Response('', { status: 500 })
  if (method === 'POST') view = then.shift() ?? view
  else if (url === '/api/models/restart' && then.length > 0) view = then.shift()!
  return Response.json(view)
}) as unknown as typeof fetch
const settle = (ms = 0) => act(() => vi.advanceTimersByTimeAsync(ms))
const changed = vi.fn()

beforeEach(() => {
  vi.useFakeTimers()
  view = base
  then = []
  status = old
  asked = []
  changed.mockReset()
})
afterEach(() => {
  cleanup()
  vi.useRealTimers()
})

const open = async (s: ModelsStatus = old) => {
  render(<RestartButton status={s} onChanged={changed} fetcher={fetcher} />)
  fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
  await settle()
}

describe('Restart Fornax4j (#752)', () => {
  it('is offered only where the one running is older than the one installed, saying so', () => {
    const { container, rerender } = render(<><RestartNote status={old} /><RestartButton status={old} onChanged={changed} fetcher={fetcher} /></>)
    expect(container.textContent).toContain('Fornax4j 0.4.11 is installed, but the one running is 0.4.10. Restart it to use the new one.')
    expect(container.textContent).not.toContain('on this computer')
    rerender(<><RestartNote status={{ ...old, restart: false }} /><RestartButton status={{ ...old, restart: false }} onChanged={changed} fetcher={fetcher} /></>)
    expect(container.textContent).toBe('')
    expect(asked).toEqual([])
  })

  it('asks first, saying what stops and for how long, with Cancel beside Restart', async () => {
    await open()
    expect(screen.getByText('Restart Fornax4j?')).toBeTruthy()
    const text = document.body.textContent ?? ''
    expect(text).toContain('Fornax4j 0.4.10 stops, and 0.4.11 starts in its place.')
    expect(text).toContain('Other apps that use Fornax4j pause until it’s back. This usually takes less than a minute.')
    expect(text).toContain('Loaded now: Gemma 4 E4B.')
    expect(text).toContain('Working on 2 requests now.')
    expect(asked).toEqual(['GET /api/models/restart?offer=1'])
    const buttons = screen.getAllByRole('button').map(b => b.textContent)
    expect(buttons.slice(-2)).toEqual(['Cancel', 'Restart'])
    fireEvent.click(screen.getByRole('button', { name: 'Cancel' }))
    await settle()
    expect(screen.queryByText('Restart Fornax4j?')).toBeNull()
    // Nothing was stopped.
    expect(asked.some(a => a.startsWith('POST'))).toBe(false)
  })

  it('shows the steps as it goes, then that it is restarted', async () => {
    then = [{ ...base, state: 'stopping' }, { ...base, state: 'starting' }, { ...base, state: 'restarted' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.getByText('Restarting Fornax4j')).toBeTruthy()
    expect(document.body.textContent).toContain('Letting it finish what it’s doing…')
    await settle(1_000)
    expect(document.body.textContent).toContain('Starting…')
    await settle(1_000)
    expect(screen.getByText('Fornax4j is restarted')).toBeTruthy()
    expect(document.body.textContent).toContain('Fornax4j 0.4.11 is running.')
    fireEvent.click(screen.getByRole('button', { name: 'Done' }))
    expect(changed).toHaveBeenCalledTimes(1)
  })

  it('says what went wrong and what to do, with Try again', async () => {
    then = [{ ...base, state: 'failed', failed: 'stop' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.getByText('Fornax4j wasn’t restarted')).toBeTruthy()
    expect(document.body.textContent).toContain('Fornax4j didn’t stop. It may be busy finishing something. Try again in a moment.')
    then = [{ ...base, state: 'failed', failed: 'old-again' }]
    fireEvent.click(screen.getByRole('button', { name: /Try again|Retry/ }))
    await settle()
    expect(document.body.textContent).toContain('Fornax4j started again, but it’s still 0.4.10.')
    expect(asked.filter(a => a === 'POST /api/models/restart')).toHaveLength(2)
  })

  it('offers Try again where it can help: a stop that didn’t finish, or a start that didn’t take (#793)', async () => {
    then = [{ ...base, state: 'failed', failed: 'start' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(document.body.textContent).toContain('Fornax4j stopped, but 0.4.11 didn’t start.')
    then = [{ ...base, state: 'restarted' }]
    fireEvent.click(screen.getByRole('button', { name: /Try again|Retry/ }))
    await settle()
    expect(screen.getByText('Fornax4j is restarted')).toBeTruthy()
    expect(asked.filter(a => a === 'POST /api/models/restart')).toHaveLength(2)
  })

  it('offers no Try again where restarting starts the old version again, only what to do instead (#793)', async () => {
    then = [{ ...base, state: 'failed', failed: 'old-again' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.getByText('Fornax4j wasn’t restarted')).toBeTruthy()
    expect(document.body.textContent).toContain('Something else starts the old version, such as a login service. Update Fornax4j the way you installed it.')
    expect(screen.queryByRole('button', { name: /Try again|Retry/ })).toBeNull()
    expect(screen.getByRole('button', { name: 'Close' })).toBeTruthy()
  })

  it('without Try again the keyboard still has a way on: focus stays in the sheet, and Return is Close (#793)', async () => {
    then = [{ ...base, state: 'failed', failed: 'old-again' }]
    await open()
    const restart = screen.getByRole('button', { name: 'Restart' })
    restart.focus()
    fireEvent.click(restart)
    await settle()
    expect(screen.getByText('Fornax4j wasn’t restarted')).toBeTruthy()
    expect(screen.queryByRole('button', { name: /Try again|Retry/ })).toBeNull()
    // The Restart pressed is gone and nothing took its place in the row: the keyboard is in the sheet, not on nothing.
    expect(document.activeElement).toBe(screen.getByRole('dialog'))
    expect(screen.getByRole('button', { name: 'Close' }).dataset.intent).toBe('default')
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Enter' })
    await settle()
    expect(screen.queryByText('Fornax4j wasn’t restarted')).toBeNull()
    expect(changed).toHaveBeenCalledTimes(1)
  })

  it('never kills a server too old to be asked to stop: says how to, by its process, and checks again', async () => {
    then = [{ ...base, state: 'stop-yourself', pid: 4242, process: 'java' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.getByText('Fornax4j 0.4.10 can’t be restarted from Mail')).toBeTruthy()
    const text = document.body.textContent ?? ''
    expect(text).toContain('kill 4242')
    expect(text).toContain('Or quit the process “java” with ID 4242 in System Monitor.')
    // Still running: said so.
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(document.body.textContent).toContain('Fornax4j 0.4.10 is still running.')
    // Stopped by hand: Check again starts the one installed.
    status = { ...old, state: 'running', stuck: null, version: '0.4.11', restart: false }
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(screen.getByText('Fornax4j is restarted')).toBeTruthy()
    expect(asked.filter(a => a === 'POST /api/models/check')).toHaveLength(2)
  })

  it('with work that would stop, Restart isn’t the default: focus starts on Cancel, and Return stops nothing', async () => {
    for (const busy of [{ working: 2 }, { working: 0, downloading: ['Qwen3 8B'] }, { working: null }]) {
      view = { ...base, ...busy }
      await open()
      const restart = screen.getByRole('button', { name: 'Restart' })
      expect(restart.dataset.intent).toBe('destructive')
      expect(document.activeElement).toBe(screen.getByRole('button', { name: 'Cancel' }))
      // Why it isn't: the work is said, or that Fornax4j doesn't say.
      expect(document.body.textContent).toMatch(busy.working === null ? /doesn’t say what it’s working on now/ : /Working on 2 requests|Downloading now: Qwen3 8B/)
      fireEvent.keyDown(screen.getByText(/Fornax4j 0.4.10 stops/), { key: 'Enter' })
      await settle()
      expect(asked.some(a => a.startsWith('POST'))).toBe(false)
      expect(screen.getByText('Restart Fornax4j?')).toBeTruthy()
      cleanup()
    }
  })

  it('by keyboard: Escape is Cancel, Return is Restart when it’s idle, and focus stays in the sheet as its buttons change', async () => {
    view = { ...base, working: 0 }
    await open()
    expect(screen.getByRole('button', { name: 'Restart' }).dataset.intent).toBe('default')
    expect(document.body.textContent).toContain('Fornax4j isn’t working on anything now.')
    fireEvent.keyDown(screen.getByRole('dialog'), { key: 'Escape' })
    await settle()
    expect(screen.queryByText('Restart Fornax4j?')).toBeNull()
    expect(asked.some(a => a.startsWith('POST'))).toBe(false)
    then = [{ ...base, working: 0, state: 'stopping' }, { ...base, working: 0, state: 'restarted' }]
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    // Return anywhere in the sheet but on another button: its default, Restart.
    fireEvent.keyDown(screen.getByText('Loaded now: Gemma 4 E4B.'), { key: 'Enter' })
    await settle()
    expect(asked.at(-1)).toBe('POST /api/models/restart')
    expect(screen.getByText('Restarting Fornax4j')).toBeTruthy()
    // The button pressed is gone: the keyboard is in the sheet, not on nothing.
    expect(document.activeElement).toBe(screen.getByRole('dialog'))
  })

  it('stops asking once the sheet is closed, the restart going on in the background', async () => {
    then = [{ ...base, state: 'stopping' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    await settle(1_000)
    fireEvent.click(screen.getByRole('button', { name: 'Continue in the background' }))
    expect(changed).toHaveBeenCalledTimes(1)
    const n = asked.length
    await settle(5_000)
    expect(asked).toHaveLength(n)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('says so when the Mail service can’t be asked, and the button opens it again', async () => {
    const failing = vi.fn(async (url: string, init?: RequestInit) => {
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      return new Response('oops', { status: 500 })
    }) as unknown as typeof fetch
    render(<RestartButton status={old} onChanged={changed} fetcher={failing} />)
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    expect(screen.getByText('Couldn’t ask the Mail service')).toBeTruthy()
    fireEvent.click(screen.getByRole('button', { name: 'Close' }))
    await settle()
    expect(screen.queryByText('Couldn’t ask the Mail service')).toBeNull()
    // Opens again: not left open with nothing shown.
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    expect(screen.getByText('Couldn’t ask the Mail service')).toBeTruthy()
    expect(asked).toEqual(['GET /api/models/restart?offer=1', 'GET /api/models/restart?offer=1'])
  })

  it('a Restart the service can’t answer, malformed or refused, says so rather than nothing', async () => {
    let looks = 0
    const bad = vi.fn(async (url: string, init?: RequestInit) => {
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      if (init?.method === 'POST') return new Response('{not json', { status: 200 })
      return looks++ === 0 ? Response.json(base) : new Response('', { status: 500 })
    }) as unknown as typeof fetch
    render(<RestartButton status={old} onChanged={changed} fetcher={bad} />)
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.getByText('Couldn’t ask the Mail service')).toBeTruthy()
    expect(asked).toEqual(['GET /api/models/restart?offer=1', 'POST /api/models/restart', 'GET /api/models/restart?offer=1'])
  })

  it('a Restart that didn’t begin, the offer still standing, never says the steps are done', async () => {
    const refused = vi.fn(async (url: string, init?: RequestInit) => {
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      return init?.method === 'POST' ? new Response('', { status: 500 }) : Response.json(base)
    }) as unknown as typeof fetch
    render(<RestartButton status={old} onChanged={changed} fetcher={refused} />)
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    expect(screen.queryByText('Restarting Fornax4j')).toBeNull()
    expect(screen.getByText('Couldn’t ask the Mail service')).toBeTruthy()
    expect(asked).toEqual(['GET /api/models/restart?offer=1', 'POST /api/models/restart', 'GET /api/models/restart?offer=1'])
  })

  it('Check again says only what it found: not "still running" when it couldn’t look, or none runs', async () => {
    then = [{ ...base, state: 'stop-yourself', pid: 4242, process: 'java' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    // Stopped by hand, but the one installed didn't start.
    status = { ...old, state: 'not-running', stuck: 'not-started', version: null, restart: false }
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(document.body.textContent).not.toContain('is still running')
    expect(document.body.textContent).toContain('Fornax4j isn’t running now, but 0.4.11 didn’t start.')
    // The service couldn't be asked.
    status = null as unknown as ModelsStatus
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(document.body.textContent).not.toContain('is still running')
    expect(document.body.textContent).toContain('Mail couldn’t check. Try again in a moment.')
  })

  it('Check again: a server newer than the one installed is restarted; another old one is named, not "still running"', async () => {
    then = [{ ...base, state: 'stop-yourself', pid: 4242, process: 'java' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    // Another old one, too old for Mail, runs in its place.
    status = { ...old, version: '0.4.9' }
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(document.body.textContent).not.toContain('is still running')
    expect(document.body.textContent).toContain('Fornax4j 0.4.9 is running now, not 0.4.11.')
    // One newer than the one installed: restarted.
    status = { ...old, state: 'running', stuck: null, version: '0.4.12', restart: false }
    fireEvent.click(screen.getByRole('button', { name: 'Check again' }))
    await settle()
    expect(screen.getByText('Fornax4j is restarted')).toBeTruthy()
    expect(document.body.textContent).toContain('Fornax4j 0.4.12 is running.')
  })

  it('Check again: each answer the service can give, restarted only where Mail can use the one running', () => {
    const sheet: RestartView = { ...base, state: 'stop-yourself', pid: 4242, process: 'java' }
    const running = (version: string, restart: boolean): ModelsStatus => ({ ...old, state: 'running', stuck: null, needs: null, version, restart })
    // The shapes FornaxModels.status gives: version only from a server running or one too old; none for needs-update.
    const table: readonly (readonly [string, ModelsStatus | null, ReturnType<typeof checked>])[] = [
      ['none running', { ...old, stuck: 'not-started', needs: null, version: null, restart: false },
        { say: 'Fornax4j isn’t running now, but 0.4.11 didn’t start. Check again, or start it in a terminal with fornax server.' }],
      ['too old, the same version', old, { say: 'Fornax4j 0.4.10 is still running.' }],
      ['too old, another version', { ...old, version: '0.4.9' },
        { say: 'Fornax4j 0.4.9 is running now, not 0.4.11. Stop it too, then check again.' }],
      ['needs-update', { ...old, state: 'needs-update', stuck: null, needs: null, version: null, restart: false },
        { say: 'The Fornax4j running now is newer than Mail can use. Update Liberation Mail to use its models.' }],
      ['none running, none tried', { ...old, stuck: null, needs: null, version: null, restart: false },
        { say: 'Fornax4j isn’t running now, but 0.4.11 didn’t start. Check again, or start it in a terminal with fornax server.' }],
      ['none can be started here', { ...old, stuck: 'not-here', needs: null, version: null, restart: false },
        { say: 'Fornax4j isn’t running now, but 0.4.11 didn’t start. Check again, or start it in a terminal with fornax server.' }],
      ['not installed now', { ...old, stuck: 'not-installed', needs: null, version: null, installed: null, restart: false },
        { say: 'Fornax4j isn’t running now, and it isn’t installed. You can get it at fornax4j.org, then check again.' }],
      ['installed for all users with no record of it, where Mail can’t start it (#805)', { ...old, stuck: 'all-users', launcher: '/usr/bin/fornax', needs: null, version: null, installed: null, restart: false },
        { say: 'Fornax4j isn’t running now. Its fornax command is at /usr/bin/fornax, from an older Fornax4j Studio, so Mail can’t start it. Update Fornax4j Studio, or start it in a terminal with /usr/bin/fornax server, then check again.' }],
      ['installed by a Fornax4j Studio since moved (#805)', { ...old, stuck: 'install-moved', app: '/Applications/Fornax4j Studio.app', needs: null, version: null, installed: null, restart: false },
        { say: 'Fornax4j isn’t running now, and Fornax4j Studio has moved or been removed since it was last opened (it was at /Applications/Fornax4j Studio.app). Open Fornax4j Studio once, where it is now, or get it again at fornax4j.org if you removed it, then check again.' }],
      ['the one installed too old now', { ...old, version: null, installed: '0.4.9', restart: false },
        { say: 'Fornax4j isn’t running now, and the one installed is too old for Mail to start. Update Fornax4j the way you installed it, then check again.' }],
      ['usable, a pre-release of the one installed', running('0.4.11-rc.1', true),
        { say: 'Fornax4j 0.4.11-rc.1 is running now, not 0.4.11. Stop it too, then check again.' }],
      ['usable, and a later one installed since', { ...running('0.4.11', true), installed: '0.4.12' },
        { say: 'Fornax4j 0.4.11 is running now, not 0.4.12. Stop it too, then check again.' }],
      ['the one installed', running('0.4.11', false), { restarted: '0.4.11' }],
      ['newer and usable', running('0.4.12', false), { restarted: '0.4.12' }],
      ['unreachable', null, { say: 'Mail couldn’t check. Try again in a moment.' }],
    ]
    for (const [what, answer, said] of table) expect([what, checked(answer, sheet)]).toEqual([what, said])
  })

  it('under a login service, names the service to stop instead', async () => {
    then = [{ ...base, state: 'stop-yourself', pid: 4242, process: 'java', unit: 'fornax4j-0.4.service' }]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    const text = document.body.textContent ?? ''
    expect(text).toContain('systemctl --user stop fornax4j-0.4.service')
    expect(text).not.toContain('kill 4242')
  })

  it('while Restart is being asked, never shows its steps done', async () => {
    let answer!: (r: Response) => void
    const slow = vi.fn(async (url: string, init?: RequestInit) => {
      asked.push(`${init?.method ?? 'GET'} ${url}`)
      return init?.method === 'POST' ? new Promise<Response>(r => { answer = r }) : Response.json(base)
    }) as unknown as typeof fetch
    render(<RestartButton status={old} onChanged={changed} fetcher={slow} />)
    fireEvent.click(screen.getByRole('button', { name: 'Restart Fornax4j…' }))
    await settle()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    const states = [...document.querySelectorAll('.desk-task')].map(t => (t as HTMLElement).dataset.state)
    expect(states).toEqual(['working', 'waiting'])
    answer(Response.json({ ...base, state: 'stopping' }))
    await settle()
    expect(document.body.textContent).toContain('Letting it finish what it’s doing…')
  })

  it('a look while it goes that finds none under way (the service lost it) says so, never the steps done', async () => {
    then = [{ ...base, state: 'stopping' }, base]
    await open()
    fireEvent.click(screen.getByRole('button', { name: 'Restart' }))
    await settle()
    await settle(1_000)
    expect(screen.queryByText('Restarting Fornax4j')).toBeNull()
    expect(screen.getByText('Couldn’t ask the Mail service')).toBeTruthy()
    // Its Close button, not nothing, has the keyboard: the sheet does.
    expect(document.activeElement).not.toBe(document.body)
  })
})

describe('Restart Fornax4j: what each answer shows (#752)', () => {
  const v = (state: RestartView['state']): RestartView => ({ ...base, state })
  // [the answer, what it answered (the sheet opening, Restart, a look while it goes), what the sheet shows]
  const table: [RestartView | null, 'open' | 'restart' | 'poll', 'unknown' | 'keep' | RestartView['state']][] = [
    [null, 'open', 'unknown'],
    [null, 'restart', 'unknown'],
    [null, 'poll', 'keep'],
    [v('none'), 'open', 'none'],
    [v('none'), 'restart', 'none'],
    [v('none'), 'poll', 'none'],
    [v('offered'), 'open', 'offered'],
    // Pressed, but none began, or the service lost it: never the steps shown done.
    [v('offered'), 'restart', 'unknown'],
    [v('offered'), 'poll', 'unknown'],
    ...(['stopping', 'starting', 'restarted', 'failed', 'stop-yourself'] as const).flatMap(s =>
      (['open', 'restart', 'poll'] as const).map(from => [v(s), from, s] as [RestartView, typeof from, typeof s])),
  ]
  it.each(table.map(([a, from, want]) => [a?.state ?? 'no answer', from, want, a] as const))('%s, after %s: %s', (_, from, want, answer) => {
    const got = shown(answer, from)
    expect(typeof got === 'string' ? got : got.state).toBe(want)
  })
})
