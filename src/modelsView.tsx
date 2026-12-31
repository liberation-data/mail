import { Button, CodeBlock } from '@liberation-data/desk/react'
import { size } from './source'
import { useState } from 'react'
import type { MouseEvent, ReactNode } from 'react'
import { usePreferences } from './accounts'
import { JOBS_WITH_REAL_MAIL, ROLE_LABELS, modelDoes, modelName, roleState, useModelsStatus } from './models'
import type { ModelJob, Models, ModelsStatus, RoleStatus } from './models'
import { useFornaxInstall } from './fornaxInstall'
import type { Install } from './fornaxInstall'
import { FornaxInstallView, offeredModel, showsInstall } from './fornaxInstallView'
import { ServiceSummaries } from './settingsRows'
import { RestartOffer } from './fornaxRestart'

/**
 * Settings › On-device AI with real mail: what the Mail service found of Fornax4j, each role's model, and Summarise long
 * conversations, the switch for the one job a model does so far (#719): its home, beside the model it runs.
 */
export function ServiceModelsSettings() {
  const { status, loaded, checking, check, download } = useModelsStatus()
  const install = useFornaxInstall(status?.stuck === 'not-installed')
  // A service from before the setting has no switch to show.
  const [prefs] = usePreferences()
  const switches = modelDoes('summary') && prefs?.summaries !== undefined ? <ServiceSummaries /> : undefined
  return <ModelsStatusView status={status} loaded={loaded} checking={checking} onCheck={check} onDownload={download} install={install} {...(switches ? { switches } : {})} />
}

/** The page itself, for any status (the tests render it directly). */
export function ModelsStatusView({
  status,
  loaded,
  checking,
  onCheck,
  onDownload = async () => {},
  jobs = JOBS_WITH_REAL_MAIL,
  install,
  switches,
}: {
  readonly status: ModelsStatus | null
  readonly loaded: boolean
  readonly checking: boolean
  readonly onCheck: () => void
  readonly onDownload?: Models['download']
  /** What the models do so far: the rest are listed as planned, and nobody is asked to download a model for them. */
  readonly jobs?: ReadonlySet<ModelJob>
  /** The offer to install Fornax4j, where none runs. */
  readonly install?: Install
  /** The switches for what the models do (Summarise long conversations), shown above the models they use. */
  readonly switches?: ReactNode
}) {
  if (!loaded) return <p className="desk-text-muted">Asking the Mail service…</p>
  const missing = status?.state === 'running' ? status.roles.filter(r => r.available === false && jobs.has(r.role)) : []
  const working = status?.roles.filter(r => jobs.has(r.role)) ?? []
  const planned = status?.roles.filter(r => !jobs.has(r.role)) ?? []
  // Installed, and the service has looked since: how Fornax4j is, and Start Fornax4j, are the page's again.
  const installing = install && status?.state === 'not-running' && showsInstall(install.view) && (install.view.state !== 'installed' || status.stuck === 'not-installed')
  return (
    <div className="settings-rows models-status">
      {installing ? <FornaxInstallView install={install} model={offeredModel(status)} /> : <Summary status={status} />}
      {!installing && status?.restart && <RestartOffer status={status} onChanged={onCheck} />}
      {!installing && !status?.restart && status?.state !== 'running' && status?.state !== 'needs-update' && (
        <div className="models-check">
          <Button onClick={onCheck} disabled={checking}>
            {startable(status) ? (checking ? 'Starting…' : 'Start Fornax4j') : checking ? 'Checking…' : 'Check again'}
          </Button>
        </div>
      )}
      {status && (switches || working.length > 0) && (
        <div className="models-absent">
          {switches}
          {working.length > 0 && <RoleRows roles={working} />}
        </div>
      )}
      {planned.length > 0 && (
        <div className="models-absent">
          <p className="desk-text-small desk-text-muted">Planned, and not used by Mail yet:</p>
          <RoleRows roles={planned} planned />
        </div>
      )}
      {missing.length > 0 && <MissingModels missing={missing} onDownload={onDownload} />}
    </div>
  )
}

/** Whether pressing the button may start Fornax4j: not where it is known that Mail can't. */
const startable = (s: ModelsStatus | null): boolean => s?.state === 'not-running' && (!s.stuck || s.stuck === 'not-started')

/** Why Fornax4j isn't running, and what to do: a title and a sentence or two. */
function absent({ stuck, version, needs, restart }: ModelsStatus): readonly [string, ReactNode] {
  switch (stuck) {
    case 'not-installed':
      return [
        'Fornax4j isn’t installed',
        <>
          Mail works without it, but writes no summaries. You can get it at{' '}
          <a href="https://fornax4j.org/" target="_blank" rel="noreferrer">fornax4j.org</a>. Mail starts it by itself once it is installed.
        </>,
      ]
    case 'too-old':
      // A later one installed: restarting is all it needs, which RestartOffer, below, says (#752).
      if (version && restart) return [`Fornax4j ${version} is too old for Mail`, `Mail needs ${needs ?? 'a newer one'}${needs ? ' or newer' : ''}.`]
      return version
        ? [`Fornax4j ${version} is too old for Mail`, `Mail needs ${needs ?? 'a newer one'}${needs ? ' or newer' : ''}. Update Fornax4j the way you installed it, then restart it. Mail joins it by itself.`]
        : ['The Fornax4j on this computer is too old for Mail to start', `Mail needs ${needs ?? 'a newer one'}${needs ? ' or newer' : ''}. Update Fornax4j the way you installed it. Mail starts it by itself once it is updated.`]
    case 'not-started':
      return ['Fornax4j hasn’t started', 'It is installed, and Mail tried to start it, but it isn’t running yet. Mail keeps looking for it. If it doesn’t come, start it again here.']
    case 'not-here':
      return ['Fornax4j isn’t running', 'Mail can’t start it on Windows yet. Start it in a terminal, and Mail finds it by itself.']
    default:
      return ['Fornax4j isn’t running', 'Mail works without it, but writes no summaries.']
  }
}

function Summary({ status }: { readonly status: ModelsStatus | null }) {
  if (!status) return <p className="signin-status bad" role="status">Mail couldn’t reach its service to ask about its models.</p>
  switch (status.state) {
    case 'running':
      return (
        <p className="desk-text-small desk-text-muted" role="status">
          Fornax4j{status.version ? ` ${status.version}` : ''} is running on this computer.{' '}
          Its models do Mail’s AI here, and your mail is never sent anywhere to be read.
          {status.startedByMail &&
            ' Mail started it. It keeps running after you quit Mail, for your other apps too; stop it in Fornax4j Studio.'}
        </p>
      )
    case 'needs-update':
      return (
        <p className="signin-status bad" role="status">
          This Fornax4j is newer than Mail can use. Update Liberation Mail to use its models.
        </p>
      )
    default: {
      const [title, text] = absent(status)
      return (
        <div className="models-absent" role="status">
          <p className="models-absent-title">{title}</p>
          <p className="desk-text-small desk-text-muted">Mail’s AI runs on Fornax4j, on this computer. {text}</p>
          {status.stuck === 'not-here' && <CodeBlock code="fornax server" language="shell" label="Start Fornax4j in a terminal" />}
        </div>
      )
    }
  }
}

/** Each role's model and its state: one not downloaded is a problem only when Mail uses it (not `planned`). */
function RoleRows({ roles, planned = false }: { readonly roles: readonly RoleStatus[]; readonly planned?: boolean }) {
  const byRole = new Map(roles.map(r => [r.role, r]))
  return (
    <dl className="models">
      {ROLE_LABELS.map(([role, label]) => {
        const r = byRole.get(role)
        if (!r) return null
        const state = roleState(r)
        return (
          <div key={role}>
            <dt>{label}</dt>
            {/* Said when it changes, for a screen reader: a download begun, and the model here. */}
            <dd {...(planned ? {} : { 'aria-live': 'polite', 'aria-atomic': true })}>
              <span className="models-name">{modelName(r)}</span>
              {state && <span className={`models-state${r.available === false && !r.download && !planned ? ' bad' : ''}`}>{state}</span>}
            </dd>
          </div>
        )
      })}
    </dl>
  )
}

/** The models Mail uses that aren't here, each to download; one that several jobs share, once. */
function MissingModels({ missing, onDownload }: { readonly missing: readonly RoleStatus[]; readonly onDownload: Models['download'] }) {
  return [...new Map(missing.map(r => [r.model, r])).values()].map(r => <MissingModel key={r.model} model={r} onDownload={onDownload} />)
}

/** Why a download failed, and what to do. */
function problemText(r: RoleStatus): string {
  switch (r.problem) {
    case 'network': return 'Couldn’t reach the download. Check your internet connection.'
    case 'no-space': return `There isn’t enough room on this computer${r.bytes ? `: it needs ${size(r.bytes)}` : ''}. Make room, then try again.`
    case 'not-genuine': return 'What was downloaded isn’t the file that was published, so it wasn’t kept.'
    default: return `${modelName(r)} couldn’t be downloaded.`
  }
}

function MissingModel({ model: r, onDownload }: { readonly model: RoleStatus; readonly onDownload: Models['download'] }) {
  const name = modelName(r)
  // What was asked, in the button's words, until it is answered: a look meanwhile may already find the download begun or gone.
  const [asking, setAsking] = useState<'Starting…' | 'Stopping…' | null>(null)
  // Download becomes Cancel under the pointer: a double-click, or a press while Fornax4j is still asked, does nothing more.
  const press = (cancel: boolean) => (e: MouseEvent) => {
    if (asking || e.detail > 1) return
    setAsking(cancel ? 'Stopping…' : 'Starting…')
    void onDownload(r.role, cancel).finally(() => setAsking(null))
  }
  // Absent from a service from before it could; off, in a Fornax4j that downloads for nobody.
  if (r.problem === undefined || r.problem === 'off') {
    return (
      <div className="models-absent">
        <p className="desk-text-small desk-text-muted">To download {name}, open Fornax4j Studio’s Models window, or run this in a terminal.</p>
        <CodeBlock code={`fornax pull ${r.model}`} language="shell" label="Download in a terminal" />
      </div>
    )
  }
  if (r.download) {
    const { done, total } = r.download
    return (
      <div className="models-absent">
        <p>Downloading {name}{total ? `: ${size(done ?? 0)} of ${size(total)}` : '…'}</p>
        {total ? <progress className="models-progress" aria-label={`Downloading ${name}`} value={done ?? 0} max={total} /> : null}
        <p className="desk-text-small desk-text-muted">It goes on if you close Settings or quit Mail.</p>
        {/* The same key as Download's: one button, so the focus stays on it. */}
        <div key="button" className="models-check">
          <Button onClick={press(true)} aria-disabled={asking !== null}>{asking ?? 'Cancel'}</Button>
        </div>
      </div>
    )
  }
  return (
    <div className="models-absent">
      {r.problem && <p className="signin-status bad" role="alert">{problemText(r)}</p>}
      {!r.problem && (
        <p className="desk-text-small desk-text-muted">Mail needs {name}{r.bytes ? `, ${size(r.bytes)} to download` : ''}. It is kept on this computer, for your other apps too.</p>
      )}
      <div key="button" className="models-check">
        <Button onClick={press(false)} aria-disabled={asking !== null}>{asking ?? (r.problem ? 'Try again' : 'Download')}</Button>
      </div>
    </div>
  )
}
