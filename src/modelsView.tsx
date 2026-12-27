import { Button, CodeBlock } from '@liberation-data/desk/react'
import type { ReactNode } from 'react'
import { usePreferences } from './accounts'
import { JOBS_WITH_REAL_MAIL, ROLE_LABELS, modelName, roleState, useModelsStatus } from './models'
import type { ModelJob, ModelsStatus, RoleStatus } from './models'

/** Settings › On-device AI with real mail: what the Mail service found of Fornax4j, and each role's model. */
export function ServiceModelsSettings() {
  const { status, loaded, checking, check } = useModelsStatus()
  const [prefs] = usePreferences()
  return <ModelsStatusView status={status} loaded={loaded} checking={checking} onCheck={check} summariesOff={prefs?.summaries === false} />
}

/** The page itself, for any status (the tests render it directly). */
export function ModelsStatusView({
  status,
  loaded,
  checking,
  onCheck,
  jobs = JOBS_WITH_REAL_MAIL,
  summariesOff = false,
}: {
  readonly status: ModelsStatus | null
  readonly loaded: boolean
  readonly checking: boolean
  readonly onCheck: () => void
  /** What the models do so far: the rest are listed as planned, and nobody is asked to download a model for them. */
  readonly jobs?: ReadonlySet<ModelJob>
  /** Summarise long conversations is off, as it is until turned on (#663): said here, or the page reads as if they are written. */
  readonly summariesOff?: boolean
}) {
  if (!loaded) return <p className="desk-text-muted">Asking the Mail service…</p>
  const missing = status?.state === 'running' ? status.roles.filter(r => r.available === false && jobs.has(r.role)) : []
  const working = status?.roles.filter(r => jobs.has(r.role)) ?? []
  const planned = status?.roles.filter(r => !jobs.has(r.role)) ?? []
  return (
    <div className="settings-rows models-status">
      <Summary status={status} />
      {status?.state !== 'running' && status?.state !== 'needs-update' && (
        <div className="models-check">
          <Button onClick={onCheck} disabled={checking}>
            {startable(status) ? (checking ? 'Starting…' : 'Start Fornax4j') : checking ? 'Checking…' : 'Check again'}
          </Button>
        </div>
      )}
      {status && (summariesOff || working.length > 0) && (
        <div className="models-absent">
          {summariesOff && <p className="desk-text-small desk-text-muted">Summaries of long conversations are off. You can turn them on in Settings › Reading.</p>}
          {working.length > 0 && <RoleRows roles={working} />}
        </div>
      )}
      {planned.length > 0 && (
        <div className="models-absent">
          <p className="desk-text-small desk-text-muted">Planned, and not used by Mail yet:</p>
          <RoleRows roles={planned} planned />
        </div>
      )}
      {missing.length > 0 && <MissingModels missing={missing} />}
    </div>
  )
}

/** Whether pressing the button may start Fornax4j: not where it is known that Mail can't. */
const startable = (s: ModelsStatus | null): boolean => s?.state === 'not-running' && (!s.stuck || s.stuck === 'not-started')

/** Why Fornax4j isn't running, and what to do: a title and a sentence or two. */
function absent({ stuck, version, needs }: ModelsStatus): readonly [string, ReactNode] {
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
      return version
        ? [`Fornax4j ${version} is too old for Mail`, `Mail needs ${needs ?? 'a newer one'}${needs ? ' or newer' : ''}. Update Fornax4j the way you installed it, then restart it. Mail joins it by itself.`]
        : ['The Fornax4j on this computer is too old for Mail to start', `Mail needs ${needs ?? 'a newer one'}${needs ? ' or newer' : ''}. Update Fornax4j the way you installed it. Mail starts it by itself once it is updated.`]
    case 'not-started':
      return ['Fornax4j hasn’t started', 'It is installed, and Mail tried to start it, but it isn’t running yet. Mail keeps looking for it. If it doesn’t come, start it again here.']
    case 'not-here':
      return ['Fornax4j isn’t running', 'Mail can’t start it on this computer yet. Start it in a terminal, and Mail finds it by itself.']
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
            <dd>
              <span className="models-name">{modelName(r)}</span>
              {state && <span className={`models-state${r.available === false && !planned ? ' bad' : ''}`}>{state}</span>}
            </dd>
          </div>
        )
      })}
    </dl>
  )
}

function MissingModels({ missing }: { readonly missing: readonly RoleStatus[] }) {
  const ids = [...new Set(missing.map(r => r.model))]
  return (
    <div className="models-absent">
      <p className="desk-text-small desk-text-muted">
        To download {ids.length === 1 ? 'the missing model' : 'the missing models'}, open Fornax4j Studio’s Models window, or run this in a terminal.
      </p>
      <CodeBlock code={ids.map(id => `fornax pull ${id}`).join('\n')} language="shell" label="Download in a terminal" />
    </div>
  )
}
