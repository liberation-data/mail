import { useEffect, useId, useRef, useState } from 'react'
import type { MouseEvent } from 'react'
import { Button, Checkbox, Checklist } from '@liberation-data/desk/react'
import type { TaskProgress, TaskState } from '@liberation-data/desk/react'
import { size } from './source'
import type { Install, InstallOffer, InstallPhase, InstallRefusal, InstallView } from './fornaxInstall'
import { modelName } from './models'
import type { ModelsStatus } from './models'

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

/** The model the offer can bring too: its name, and its size where known. */
export interface OfferedModel {
  readonly name: string
  readonly bytes: number | null
}

/** The model for summaries, of what Settings knows of the models; null when none is named. */
export function offeredModel(status: ModelsStatus | null): OfferedModel | null {
  const r = status?.roles.find(r => r.role === 'summary')
  return r ? { name: modelName(r), bytes: r.bytes ?? null } : null
}

/** What installing Fornax4j means, how much it is, and the model with it, ticked at first. */
export function OfferText({ offer, model, ticked, onTick }: { readonly offer: InstallOffer; readonly model: OfferedModel | null; readonly ticked: boolean; readonly onTick: (on: boolean) => void }) {
  const all = model && ticked && model.bytes !== null ? offer.downloadBytes + model.bytes : null
  return (
    <>
      <p>Mail can summarise long conversations. Fornax4j runs the models on this computer, so what they read stays on it.</p>
      <ul>
        <li><strong>Shared with your other apps.</strong> Mail and other apps that use Fornax4j share one copy, and its models.</li>
        <li><strong>Starts when an app needs it,</strong> and keeps running after Mail quits.</li>
        <li><strong>Installed for you only,</strong> in <span className="fornax-install-folder">{offer.folder}</span>. No administrator password is needed.</li>
      </ul>
      <p>{`Fornax4j ${offer.version}: ${size(offer.downloadBytes)} to download, ${size(offer.diskBytes)} on disk.`}</p>
      {model && <Checkbox checked={ticked} onChange={onTick} label={`Also download ${model.name}${model.bytes === null ? '' : `, ${size(model.bytes)}`}, for summaries`} />}
      {all !== null && <p>{`About ${size(all)} to download in all.`}</p>}
    </>
  )
}

/** An install as it goes, and as it ended; [model] is the one downloaded after it, if any. */
export function InstallSteps({ view, model, inSettings = false, onRetry }: { readonly view: InstallView; readonly model: OfferedModel | null; readonly inSettings?: boolean; readonly onRetry: () => void }) {
  return (
    <>
      <Checklist items={installSteps(view)} label="Installing Fornax4j" onRetry={onRetry} />
      {view.state === 'refused' && <p className="desk-text-small desk-text-muted">Nothing was installed.</p>}
      {model && (view.state === 'installing' || view.state === 'installed') && (
        <p className="desk-text-small desk-text-muted">{model.name} is downloaded next, once Fornax4j has started.{!inSettings && ' Settings › On-device AI shows how far it is.'}</p>
      )}
    </>
  )
}

/** A press, but not the second of a double-click: the buttons change under the pointer. */
export const once = (press: () => void) => (e: MouseEvent) => {
  if (e.detail <= 1) press()
}

/** Focus on something in the [root] that goes as [state] changes, such as the button pressed, moves to the root: said by its name, and not left on nothing. */
export function useKeepsFocus(root: () => HTMLElement | null, state: string): void {
  const held = useRef<Element | null>(null)
  const now = useRef(root)
  now.current = root
  useEffect(() => {
    const onFocus = (e: FocusEvent) => {
      if (e.target instanceof Element && now.current()?.contains(e.target)) held.current = e.target
    }
    document.addEventListener('focusin', onFocus)
    return () => document.removeEventListener('focusin', onFocus)
  }, [])
  useEffect(() => {
    if (!held.current || held.current.isConnected) return
    held.current = null
    if (!document.activeElement || document.activeElement === document.body) now.current()?.focus({ preventScroll: true })
  }, [state])
}

/** In Settings: the offer and its button; the install as it goes. */
export function FornaxInstallView({ install: { view, install, cancel }, model }: { readonly install: Install; readonly model: OfferedModel | null }) {
  const [ticked, setTicked] = useState(true)
  const { offer, state } = view
  const root = useRef<HTMLDivElement>(null)
  const title = useId()
  useKeepsFocus(() => root.current, state)
  if (!offer) return null
  // One begun already, here or in another window, is as it was begun.
  const withModel = view.model ?? ticked
  const go = () => install(withModel && model !== null)
  if (state !== 'offered') {
    return (
      <div ref={root} className="fornax-install" role="group" aria-labelledby={title} tabIndex={-1}>
        <p id={title} className="models-absent-title" role="status">{state === 'installed' ? 'Fornax4j is installed' : 'Installing Fornax4j'}</p>
        <InstallSteps view={view} model={withModel ? model : null} inSettings onRetry={go} />
        {state === 'installing' && <div key="cancel" className="fornax-install-actions"><Button onClick={once(cancel)}>Cancel</Button></div>}
      </div>
    )
  }
  return (
    <div ref={root} className="fornax-install" role="group" aria-labelledby={title} tabIndex={-1}>
      <p id={title} className="models-absent-title" role="status">Fornax4j isn’t installed</p>
      <OfferText offer={offer} model={model} ticked={ticked} onTick={setTicked} />
      <div key="install" className="fornax-install-actions">
        <Button intent="default" onClick={once(go)}>Install</Button>
      </div>
    </div>
  )
}
