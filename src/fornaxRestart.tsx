/*
 * Restart Fornax4j (#752): when the Fornax4j running is older than the one installed (an update put the new files in
 * place, but the old server is still running), Settings › On-device AI offers to restart it. Never on its own: a sheet
 * says what happens first, as the server is every app's. The Mail service stops it politely and starts the installed one
 * (POST /api/models/restart); this shows the steps, then how it went. A server too old to be asked to stop is never
 * killed: the sheet says how to stop it, and checks again.
 */
import { Fragment, useCallback, useEffect, useRef, useState } from 'react'
import { Button, Checklist, CodeBlock, Sheet } from '@liberation-data/desk/react'
import type { TaskProgress } from '@liberation-data/desk/react'
import { fetchModels, serverCommand } from './models'
import type { ModelsStatus } from './models'
import { once, useKeepsFocus } from './fornaxInstallView'

/** GET and POST /api/models/restart. */
export interface RestartView {
  readonly state: 'none' | 'offered' | 'stopping' | 'starting' | 'restarted' | 'failed' | 'stop-yourself'
  readonly running: string | null
  readonly installed: string | null
  readonly loaded: readonly string[]
  readonly downloading: readonly string[]
  /** Requests under way now, every app's together; null when Fornax4j doesn't say. */
  readonly working: number | null
  /** Failed: at which step, or started again and still the old version. */
  readonly failed: 'stop' | 'start' | 'old-again' | null
  readonly pid: number | null
  readonly process: string | null
  readonly unit: string | null
}

/** How often a restart under way is asked about. */
const EVERY_MS = 1_000

async function restartView(asked: Promise<Response>): Promise<RestartView | null> {
  try {
    const res = await asked
    return res.ok ? ((await res.json()) as RestartView) : null
  } catch {
    return null
  }
}

const going = (v: RestartView | null) => v?.state === 'stopping' || v?.state === 'starting'

/**
 * What an answer from the service makes the sheet show, for every (answer, asked-by) pair: the sheet opening, Restart
 * (its POST, or the look after one refused), or a look while one goes. 'unknown': the service couldn't say, or Restart
 * was pressed and none is under way (none began, or the service lost it), so its steps are never shown done; 'keep':
 * a look while it goes that got no answer, asked again next second.
 */
export function shown(v: RestartView | null, from: 'open' | 'restart' | 'poll'): RestartView | 'unknown' | 'keep' {
  if (!v) return from === 'poll' ? 'keep' : 'unknown'
  if (v.state === 'offered' && from !== 'open') return 'unknown'
  return v
}

/** What Check again found (#752): restarted, with the version running, or what to say. */
export type Checked = { readonly restarted: string } | { readonly say: string }

/**
 * What a POST /api/models/check answer [s] means on the stop-yourself sheet [view], stopped by hand. Restarted only when
 * Mail can use the one running (state running) and it is another than the old one, with none later installed (the
 * service's restart, so a newer one counts too). Else what was found, never "still running" unless it is the same old one.
 */
export function checked(s: ModelsStatus | null, view: RestartView): Checked {
  if (!s) return { say: 'Mail couldn’t check. Try again in a moment.' }
  const now = view.running ?? 'running now'
  // What is installed now, as the service says it (updated again while the sheet was open), else what the sheet began with.
  const next = s.installed ?? view.installed ?? 'installed'
  if (s.state === 'running' && s.version && s.version !== view.running && !s.restart) return { restarted: s.version }
  // One of a newer line than Mail uses (the service gives no version then): Settings' words.
  if (s.state === 'needs-update') return { say: 'The Fornax4j running now is newer than Mail can use. Update Liberation Mail to use its models.' }
  if (!s.version) {
    if (s.state === 'running') return { say: `Fornax4j ${now} is still running.` }
    // Settings' words for why none could be started.
    if (s.stuck === 'not-installed') return { say: 'Fornax4j isn’t running now, and it isn’t installed. You can get it at fornax4j.org, then check again.' }
    if (s.stuck === 'all-users') return { say: `Fornax4j isn’t running now. Its fornax command is ${s.launcher ? `at ${s.launcher}` : 'installed for all users'}, from an older Fornax4j Studio, so Mail can’t start it. Update Fornax4j Studio, or start it in a terminal with ${serverCommand(s.launcher)}, then check again.` }
    if (s.stuck === 'install-moved') return { say: `Fornax4j isn’t running now, and Fornax4j Studio has moved or been removed since it was last opened${s.app ? ` (it was at ${s.app})` : ''}. Open Fornax4j Studio once, where it is now, or get it again at fornax4j.org if you removed it, then check again.` }
    if (s.stuck === 'too-old') return { say: 'Fornax4j isn’t running now, and the one installed is too old for Mail to start. Update Fornax4j the way you installed it, then check again.' }
    return { say: `Fornax4j isn’t running now, but ${next} didn’t start. Check again, or start it in a terminal with fornax server.` }
  }
  // Another one, still older than the one installed (or too old for Mail): named, not "still running".
  if (s.version !== view.running) return { say: `Fornax4j ${s.version} is running now, not ${next}. Stop it too, then check again.` }
  return { say: `Fornax4j ${now} is still running.` }
}

/** In Settings › On-device AI's Fornax4j section, where the one running is older than the one installed: what that means. */
export function RestartNote({ status }: { readonly status: ModelsStatus }) {
  if (!status.restart || !status.installed || !status.version) return null
  return (
    <p className="desk-text-small desk-text-muted fornax-restart">
      {`Fornax4j ${status.installed} is installed, but the one running is ${status.version}. Restart it to use the new one.`}
    </p>
  )
}

/** Restart Fornax4j…, on the Fornax4j section's title line, and the sheet it opens. */
export function RestartButton({ status, onChanged, fetcher = fetch }: {
  readonly status: ModelsStatus
  /** Told once Fornax4j has been restarted, or checked again: the page asks for the status anew. */
  readonly onChanged: () => void
  readonly fetcher?: typeof fetch
}) {
  const [open, setOpen] = useState(false)
  if (!status.restart || !status.installed || !status.version) return null
  return (
    <>
      <Button size="small" onClick={() => setOpen(true)}>Restart Fornax4j…</Button>
      {open && <RestartSheet fetcher={fetcher} onDone={() => { setOpen(false); onChanged() }} />}
    </>
  )
}

/** The question, the restart as it goes, and how it ended. */
export function RestartSheet({ fetcher = fetch, onDone }: { readonly fetcher?: typeof fetch; readonly onDone: () => void }) {
  const [view, setView] = useState<RestartView | null>(null)
  /** The service couldn't be asked how it stands (an error, no answer, one it couldn't read): said, not a blank sheet. */
  const [unknown, setUnknown] = useState(false)
  const [asked, setAsked] = useState(false)
  /** What Check again found, where it isn't restarted ([checked]'s words). */
  const [still, setStill] = useState<string | null>(null)
  const [checking, setChecking] = useState(false)
  const live = useRef(true)
  // The button pressed goes as the sheet moves on (Restart, Check again): the keyboard stays in the sheet.
  const body = useRef<HTMLDivElement>(null)
  useKeepsFocus(() => body.current?.closest<HTMLElement>('[role="dialog"]') ?? null, `${asked} ${view?.state ?? ''} ${unknown}`)
  const show = useCallback((v: RestartView | null, from: 'open' | 'restart' | 'poll') => {
    if (!live.current) return
    const s = shown(v, from)
    if (s === 'unknown') setUnknown(true)
    else if (s !== 'keep') setView(s)
  }, [])
  useEffect(() => {
    live.current = true
    void restartView(fetcher('/api/models/restart?offer=1')).then(v => show(v, 'open'))
    return () => void (live.current = false)
  }, [fetcher, show])
  // While it goes, asked again each second, until it has ended.
  const under = going(view)
  useEffect(() => {
    if (!under) return
    const timer = setInterval(() => {
      void restartView(fetcher('/api/models/restart')).then(v => show(v, 'poll'))
    }, EVERY_MS)
    return () => clearInterval(timer)
  }, [under, fetcher, show])
  const restart = useCallback(() => {
    setAsked(true)
    setStill(null)
    void restartView(fetcher('/api/models/restart', { method: 'POST' })).then(v => {
      if (!live.current) return
      // Refused: none to make now (restarted another way meanwhile, or begun in another window); the look says how it
      // stands, as [shown] reads it.
      if (v) show(v, 'restart')
      else void restartView(fetcher('/api/models/restart?offer=1')).then(n => show(n, 'restart'))
    })
  }, [fetcher, show])
  // Stopped by hand: Check again starts the one installed, as Start Fornax4j does.
  const checkAgain = useCallback(() => {
    setChecking(true)
    void fetchModels(true, fetcher).then(s => {
      if (!live.current) return
      setChecking(false)
      if (!view) return
      const c = checked(s, view)
      if ('restarted' in c) setView({ ...view, state: 'restarted', installed: c.restarted })
      else setStill(c.say)
    })
  }, [fetcher, view])

  if (unknown) {
    return (
      <Sheet open onDismiss={onDone} title="Couldn’t ask the Mail service" actions={<Button intent="default" onClick={onDone}>Close</Button>}>
        <div ref={body} className="fornax-restart-sheet"><p>Mail couldn’t tell how Fornax4j stands. Try again in a moment.</p></div>
      </Sheet>
    )
  }
  if (!view) return null
  const { state, running, installed } = view
  const now = running ?? 'running now'
  const next = installed ?? 'installed'
  if (state === 'none' || (state === 'offered' && !asked)) {
    if (state === 'none') {
      return (
        <Sheet open onDismiss={onDone} title="Fornax4j is up to date" actions={<Button intent="default" onClick={onDone}>Done</Button>}>
          <div ref={body} className="fornax-restart-sheet"><p>The Fornax4j running is the one installed, so there’s nothing to restart.</p></div>
        </Sheet>
      )
    }
    return (
      <Sheet
        open
        onDismiss={onDone}
        title="Restart Fornax4j?"
        actions={
          <Fragment key="ask">
            <Button onClick={once(onDone)}>Cancel</Button>
            {/* Work would be lost (or Fornax4j doesn't say there is none): Restart can't be taken back, so it isn't the default
                (HIG §6), Return doesn't press it, and focus starts on Cancel. Known idle, it is the default. */}
            <Button intent={idle(view) ? 'default' : 'destructive'} onClick={once(restart)}>Restart</Button>
          </Fragment>
        }
      >
        <div ref={body} className="fornax-restart-sheet">
          <p>{`Fornax4j ${now} stops, and ${next} starts in its place.`}</p>
          <p>Other apps that use Fornax4j pause until it’s back. This usually takes less than a minute. Models load again when they’re next used.</p>
          <Activity view={view} />
        </div>
      </Sheet>
    )
  }
  if (state === 'stop-yourself') {
    const command = view.unit ? `systemctl --user stop ${view.unit}` : `kill ${view.pid}`
    return (
      <Sheet
        open
        onDismiss={onDone}
        title={`Fornax4j ${now} can’t be restarted from Mail`}
        actions={
          <Fragment key="yourself">
            <Button onClick={onDone}>Close</Button>
            <Button intent="default" onClick={once(checkAgain)} aria-disabled={checking}>{checking ? 'Checking…' : 'Check again'}</Button>
          </Fragment>
        }
      >
        <div ref={body} className="fornax-restart-sheet">
          <p>{`This version is from before apps could ask Fornax4j to stop, so Mail left it running. Stop it yourself, then check again, and Mail starts ${next}.`}</p>
          <CodeBlock code={command} language="shell" label="Stop it in a terminal" />
          {!view.unit && view.pid !== null && (
            <p className="desk-text-small desk-text-muted">
              {`Or quit the process ${view.process ? `“${view.process}” ` : ''}with ID ${view.pid} in ${monitor()}.`}
            </p>
          )}
          {still && (
            <p className="signin-status bad" role="status">
              {still}
            </p>
          )}
        </div>
      </Sheet>
    )
  }
  const done = state === 'restarted'
  const failed = state === 'failed'
  return (
    <Sheet
      open
      onDismiss={onDone}
      title={done ? 'Fornax4j is restarted' : failed ? 'Fornax4j wasn’t restarted' : 'Restarting Fornax4j'}
      actions={
        done || failed
          ? <Button key="end" intent="default" onClick={onDone}>{done ? 'Done' : 'Close'}</Button>
          : <Button key="going" intent="default" onClick={onDone}>Continue in the background</Button>
      }
    >
      <div ref={body} className="fornax-restart-sheet" aria-live="polite">
        <Checklist items={steps(view)} label="Restarting Fornax4j" onRetry={restart} />
        {done && <p>{`Fornax4j ${next} is running. Mail uses it again, and so can your other apps.`}</p>}
        {!done && !failed && <p className="desk-text-small desk-text-muted">It goes on if you close this.</p>}
      </div>
    </Sheet>
  )
}

/** What Fornax4j is doing now, as far as it says. */
function Activity({ view }: { readonly view: RestartView }) {
  const { loaded, downloading, working } = view
  // Spec gap (#752): Fornax4j says neither which apps use it nor whose work is whose, so this can't name them, nor wait
  // for their work: only what is loaded, downloading and how many requests run.
  return (
    <ul className="fornax-restart-activity">
      {loaded.length > 0 && <li>{`Loaded now: ${list(loaded)}.`}</li>}
      {downloading.length > 0 && <li>{`Downloading now: ${list(downloading)}. The download stops, and has to be started again.`}</li>}
      {working !== null && working > 0 && <li>{`Working on ${working === 1 ? 'a request' : `${working} requests`} now. ${working === 1 ? 'It stops' : 'They stop'}, and the apps that asked may need to ask again.`}</li>}
      {idle(view) && <li>Fornax4j isn’t working on anything now.</li>}
      {working === null && <li>Fornax4j doesn’t say what it’s working on now. Anything it’s working on stops.</li>}
    </ul>
  )
}

/** Known to be working on nothing: no download, and no request under way (a count Fornax4j gives). */
const idle = ({ working, downloading }: RestartView) => working === 0 && downloading.length === 0

const list = (names: readonly string[]) => names.join(', ')

/** The system's own list of running programs, by its name here. */
function monitor(): string {
  const ua = typeof navigator === 'undefined' ? '' : navigator.userAgent
  return /Mac/.test(ua) ? 'Activity Monitor' : /Windows/.test(ua) ? 'Task Manager' : 'System Monitor'
}

/** The two steps, each as it stands; still offered, Restart was pressed and the service hasn't answered yet. */
export function steps(view: RestartView): TaskProgress[] {
  const now = view.running ?? 'running now'
  const next = view.installed ?? 'installed'
  const stopping = view.state === 'stopping' || view.state === 'offered'
  const stopDone = !stopping && view.failed !== 'stop'
  const stop: TaskProgress = {
    id: 'stop',
    name: `Stop Fornax4j ${now}`,
    state: stopping ? 'working' : view.failed === 'stop' ? 'failed' : 'done',
    ...(view.state === 'stopping' ? { detail: 'Letting it finish what it’s doing…' } : {}),
    ...(view.failed === 'stop' ? { error: 'Fornax4j didn’t stop. It may be busy finishing something. Try again in a moment.' } : {}),
  }
  const startFailed = view.failed === 'start' || view.failed === 'old-again'
  const start: TaskProgress = {
    id: 'start',
    name: `Start Fornax4j ${next}`,
    state: !stopDone ? 'waiting' : view.state === 'starting' ? 'working' : startFailed ? 'failed' : 'done',
    ...(view.state === 'starting' ? { detail: 'Starting…' } : {}),
    ...(view.failed === 'start' ? { error: `Fornax4j stopped, but ${next} didn’t start. Try again, or start it in a terminal with fornax server.` } : {}),
    ...(view.failed === 'old-again'
      // Restarting again starts the same old version (#793): no Try again, only what to do instead.
      ? { error: `Fornax4j started again, but it’s still ${now}. Something else starts the old version, such as a login service. Update Fornax4j the way you installed it.`, retry: false }
      : {}),
  }
  return [stop, start]
}
