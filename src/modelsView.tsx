import { Button, CodeBlock } from '@liberation-data/desk/react'
import { ROLE_LABELS, modelName, roleState, useModelsStatus } from './models'
import type { ModelsStatus, RoleStatus } from './models'

/** Settings › On-device AI with real mail: what the Mail service found of Fornax4j, and each role's model. */
export function ServiceModelsSettings() {
  const { status, loaded, checking, check } = useModelsStatus()
  return <ModelsStatusView status={status} loaded={loaded} checking={checking} onCheck={check} />
}

/** The page itself, for any status (the tests render it directly). */
export function ModelsStatusView({
  status,
  loaded,
  checking,
  onCheck,
}: {
  readonly status: ModelsStatus | null
  readonly loaded: boolean
  readonly checking: boolean
  readonly onCheck: () => void
}) {
  if (!loaded) return <p className="desk-text-muted">Asking the Mail service…</p>
  const missing = status?.state === 'running' ? status.roles.filter(r => r.available === false) : []
  return (
    <div className="settings-rows models-status">
      <Summary status={status} />
      {status?.state !== 'running' && status?.state !== 'needs-update' && (
        <div className="models-check">
          <Button onClick={onCheck} disabled={checking}>
            {checking ? 'Checking…' : 'Check again'}
          </Button>
        </div>
      )}
      {status && <RoleRows roles={status.roles} />}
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
          Fornax4j{status.version ? ` ${status.version}` : ''} is running on this computer. These models do Mail’s AI here, and your mail is never sent
          anywhere to be read.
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
            Mail’s AI runs on Fornax4j, on this computer. Open Fornax4j Studio and turn on Settings › Other apps › Let other apps use these models (it applies when
            Studio next starts), or start it in a terminal. Mail looks for it every 30 seconds.
          </p>
          <CodeBlock code="fornax server" language="shell" label="Start Fornax4j in a terminal" />
        </div>
      )
  }
}

function RoleRows({ roles }: { readonly roles: readonly RoleStatus[] }) {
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
              {state && <span className={`models-state${r.available === false ? ' bad' : ''}`}>{state}</span>}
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
