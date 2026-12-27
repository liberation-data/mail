/*
 * The offer to install Fornax4j, once (#31): over the mail, some seconds after it is there, when this computer has none and
 * there is one to install. Answered or closed, it isn't raised again; it stays in Settings › On-device AI. Mail waits for
 * nothing of it.
 */
import { useEffect, useState } from 'react'
import { Button, Sheet } from '@liberation-data/desk/react'
import { useFornaxInstall } from './fornaxInstall'
import { InstallSteps, OfferText, offeredModel } from './fornaxInstallView'
import { useModelsStatus } from './models'

/** Kept in the page's storage on this computer once the offer has been shown. */
const KEY = 'mail.fornaxOffer'
/** Long enough for the mail to be there and read before anything is asked about it. */
export const OFFER_AFTER_MS = 10_000

function shown(): boolean {
  try {
    return localStorage.getItem(KEY) !== null
  } catch {
    // Storage refused: it couldn't be kept that it was answered, and it would be asked at each start.
    return true
  }
}

function keepShown(): void {
  try {
    localStorage.setItem(KEY, 'shown')
  } catch {
    // See [shown].
  }
}

/** Someone is typing, or has something else open over the mail: not now. */
const busy = () => {
  const at = document.activeElement
  return at instanceof HTMLElement && (at.isContentEditable || /^(INPUT|TEXTAREA|SELECT|IFRAME)$/.test(at.tagName)) || document.querySelector('[role="dialog"], [role="menu"]') !== null
}

export function FornaxOffer({ fetcher = fetch }: { readonly fetcher?: typeof fetch }) {
  const [due, setDue] = useState(false)
  useEffect(() => {
    if (shown()) return
    const timer = setTimeout(() => setDue(true), OFFER_AFTER_MS)
    return () => clearTimeout(timer)
  }, [])
  return due ? <Offer fetcher={fetcher} onDone={() => setDue(false)} /> : null
}

function Offer({ fetcher, onDone }: { readonly fetcher: typeof fetch; readonly onDone: () => void }) {
  const { status } = useModelsStatus(fetcher)
  const { view, install, cancel } = useFornaxInstall(status?.stuck === 'not-installed', fetcher)
  const [ticked, setTicked] = useState(true)
  const [open, setOpen] = useState(false)
  const { offer, state } = view
  const offered = state === 'offered'
  useEffect(() => {
    if (open || !offered) return
    const show = () => {
      if (busy()) return
      keepShown()
      setOpen(true)
    }
    show()
    const timer = setInterval(show, 2_000)
    return () => clearInterval(timer)
  }, [open, offered])
  if (!open || !offer) return null
  const model = offeredModel(status)
  const go = () => install(ticked && model !== null)
  return (
    <Sheet
      open
      onDismiss={onDone}
      title={offered ? 'Install Fornax4j?' : state === 'installed' ? 'Fornax4j is installed' : 'Installing Fornax4j'}
      actions={
        offered ? (
          <>
            <Button onClick={onDone}>Not now</Button>
            <Button intent="default" onClick={go}>Install</Button>
          </>
        ) : state === 'installing' ? (
          <>
            <Button onClick={cancel}>Cancel</Button>
            <Button intent="default" onClick={onDone}>Continue in the background</Button>
          </>
        ) : (
          <Button intent="default" onClick={onDone}>{state === 'installed' ? 'Done' : 'Close'}</Button>
        )
      }
    >
      <div className="fornax-install">
        {offered ? (
          <>
            <OfferText offer={offer} model={model} ticked={ticked} onTick={setTicked} />
            <p className="desk-text-small desk-text-muted">Mail works without it. You can install it later in Settings › On-device AI.</p>
          </>
        ) : (
          <InstallSteps view={view} model={ticked ? model : null} onRetry={go} />
        )}
      </div>
    </Sheet>
  )
}
