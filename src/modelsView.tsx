import { Button, CodeBlock } from '@liberation-data/desk/react'
import { usePreferences } from './accounts'
import { JOBS_WITH_REAL_MAIL, ROLE_LABELS, modelName, roleState, useModelsStatus } from './models'
import type { ModelJob, ModelsStatus, RoleStatus } from './models'
import { useFornaxInstall } from './fornaxInstall'
import type { Install } from './fornaxInstall'
import { FornaxInstallView, showsInstall } from './fornaxInstallView'

/** Settings › On-device AI with real mail: what the Mail service found of Fornax4j, and each role's model. */
export function ServiceModelsSettings() {
  const { status, loaded, checking, check } = useModelsStatus()
  const install = useFornaxInstall(status?.state === 'not-running')
  const [prefs] = usePreferences()
  return <ModelsStatusView status={status} loaded={loaded} checking={checking} onCheck={check} install={install} summariesOff={prefs?.summaries === false} />
}

/** The page itself, for any status (the tests render it directly). */
export function ModelsStatusView({
  status,
  loaded,
  checking,
  onCheck,
  jobs = JOBS_WITH_REAL_MAIL,
  install,
  summariesOff = false,
}: {
  readonly status: ModelsStatus | null
  readonly loaded: boolean
  readonly checking: boolean
  readonly onCheck: () => void
  /** What the models do so far: the rest are listed as planned, and nobody is asked to download a model for them. */
  readonly jobs?: ReadonlySet<ModelJob>
  /** The offer to install Fornax4j, where none runs. */
  readonly install?: Install
  /** Summarise long conversations is off, as it is until turned on (#663): said here, or the page reads as if they are written. */
  readonly summariesOff?: boolean
}) {
  if (!loaded) return <p className="desk-text-muted">Asking the Mail service…</p>
  const missing = status?.state === 'running' ? status.roles.filter(r => r.available === false && jobs.has(r.role)) : []
  const working = status?.roles.filter(r => jobs.has(r.role)) ?? []
  const planned = status?.roles.filter(r => !jobs.has(r.role)) ?? []
  const installing = install && status?.state === 'not-running' && showsInstall(install.view)
  return (
    <div className="settings-rows models-status">
      {installing ? <FornaxInstallView install={install} title="Fornax4j isn’t installed" /> : <Summary status={status} />}
      {!installing && status?.state !== 'running' && status?.state !== 'needs-update' && (
        <div className="models-check">
          <Button onClick={onCheck} disabled={checking}>
            {checking ? 'Checking…' : 'Check again'}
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
    default:
      return (
        <div className="models-absent" role="status">
          <p className="models-absent-title">Fornax4j isn’t running</p>
          <p className="desk-text-small desk-text-muted">
            Mail’s AI runs on Fornax4j, on this computer. Mail works without it, but writes no summaries. Open Fornax4j Studio and turn on Settings › Other apps › Let other apps use these models (it applies when
            Studio next starts), or start it in a terminal. Mail looks for it every 30 seconds. If Fornax4j is installed, Mail
            starts it when Mail opens and when you choose Check again.
          </p>
          <CodeBlock code="fornax server" language="shell" label="Start Fornax4j in a terminal" />
        </div>
      )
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
