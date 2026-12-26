import { Button, Checklist } from '@liberation-data/desk/react'
import type { TaskProgress, TaskState } from '@liberation-data/desk/react'
import { size } from './source'
import type { Install, InstallPhase, InstallRefusal, InstallView } from './fornaxInstall'

/* The words are shared with other apps that install Fornax4j (#31): change them there first. */

const STEPS: readonly (readonly [InstallPhase, string, string])[] = [
  ['downloading', 'Download Fornax4j', 'Downloading…'],
  ['verifying', 'Check it', 'Checking that it comes from Fornax4j…'],
  ['unpacking', 'Install it', 'Installing…'],
]

/** The step a phase is part of: putting the new version in place is the end of installing it. */
const stepOf = (phase: InstallPhase | null) => Math.max(0, STEPS.findIndex(([p]) => p === (phase === 'switching' ? 'unpacking' : phase)))

/** Which step a failure belongs to. */
const FAILED_AT: Record<InstallRefusal, number> = { network: 0, 'not-genuine': 1, 'no-space': 2, unsupported: 0, 'managed-elsewhere': 0, failed: 2 }

function why(view: InstallView): string {
  switch (view.refusal) {
    case 'network': return 'Couldn’t reach the download. Check your internet connection.'
    case 'not-genuine': return 'This download isn’t the one Fornax4j published, so it wasn’t installed.'
    case 'no-space': return view.offer ? `Needs ${size(view.offer.diskBytes)} free in ${view.offer.folder}. Make room there.` : 'There isn’t enough room for it.'
    case 'unsupported': return 'Fornax4j can’t be installed from here on this computer yet.'
    case 'managed-elsewhere': return 'Fornax4j was installed by this computer’s package manager. Update it there.'
    default: return 'Fornax4j couldn’t be installed.'
  }
}

/** The steps of [view]'s install, each as it stands. */
export function installSteps(view: InstallView): TaskProgress[] {
  const failed = view.state === 'refused'
  const at = view.state === 'installed' ? STEPS.length : failed ? FAILED_AT[view.refusal ?? 'failed'] : stepOf(view.phase)
  return STEPS.map(([id, name, working], n) => {
    const state: TaskState = n < at ? 'done' : n > at ? 'waiting' : failed ? 'failed' : 'working'
    const detail = state !== 'working' ? undefined : id === 'downloading' && view.done && view.total ? `${size(view.done)} of ${size(view.total)}` : working
    return { id, name, state, ...(detail ? { detail } : {}), ...(state === 'failed' ? { error: why(view) } : {}) }
  })
}

/** Whether there is anything of installing to show. An offer that couldn't be had isn't: the ways to start Fornax4j by hand are. */
export const showsInstall = (view: InstallView) => view.offer !== null

/** What installing Fornax4j means, and its button; the install as it goes. In Settings, and in first run ([onLater]: a way past it). */
export function FornaxInstallView({ install: { view, install, cancel }, title, onLater }: { readonly install: Install; readonly title: string; readonly onLater?: () => void }) {
  const { offer, state } = view
  if (!offer) return null
  if (state !== 'offered') {
    return (
      <div className="fornax-install">
        <p className="models-absent-title">{state === 'installed' ? 'Fornax4j is installed' : 'Installing Fornax4j'}</p>
        <Checklist items={installSteps(view)} label="Installing Fornax4j" onRetry={install} />
        {state === 'installing' && <div className="fornax-install-actions"><Button onClick={cancel}>Cancel</Button></div>}
        {state === 'refused' && <p className="desk-text-small desk-text-muted">Nothing was installed.</p>}
      </div>
    )
  }
  return (
    <div className="fornax-install">
      <p className="models-absent-title">{title}</p>
      <p>Mail can summarise long conversations. Fornax4j runs the models on this computer, so what they read stays on it.</p>
      <ul>
        <li><strong>Shared with your other apps.</strong> Mail and other apps that use Fornax4j share one copy, and its models.</li>
        <li><strong>Starts when an app needs it,</strong> and keeps running after Mail quits.</li>
        <li><strong>Installed for you only,</strong> in <span className="fornax-install-folder">{offer.folder}</span>. No administrator password is needed.</li>
      </ul>
      <p>{`Fornax4j ${offer.version}: ${size(offer.downloadBytes)} to download, ${size(offer.diskBytes)} on disk.`}</p>
      <div className="fornax-install-actions">
        {onLater && <Button onClick={onLater}>Not now</Button>}
        <Button intent="default" onClick={install}>Install</Button>
      </div>
      {onLater && <p className="desk-text-small desk-text-muted">Mail works without it. You can install it later in Settings › On-device AI.</p>}
    </div>
  )
}
