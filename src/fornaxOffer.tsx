/*
 * The offer to install Fornax4j, once (#31): over the mail, some seconds after it is there, when this computer has none and
 * there is one to install. Answered or closed, it isn't raised again; it stays in Settings › On-device AI. Mail waits for
 * nothing of it.
 */
import { Fragment, useEffect, useRef, useState } from 'react'
import type { RefObject } from 'react'
import { Button, Sheet } from '@liberation-data/desk/react'
import { usePreferences } from './accounts'
import { NO_INSTALL, useFornaxInstall } from './fornaxInstall'
import { InstallSteps, OfferText, offeredModel, once, useKeepsFocus } from './fornaxInstallView'
import { useModelsStatus } from './models'

/** Kept in the page's storage on this computer once the offer has been shown. */
const KEY = 'mail.fornaxOffer'
/** Long enough for the mail to be there and read before anything is asked about it. */
export const OFFER_AFTER_MS = 10_000
/** Not so soon after a key or a press: Return or Space, meant for the mail, would answer it. */
const QUIET_MS = 5_000
/** How long an offer is asked for: the service's first look for Fornax4j, starting one, takes under a minute. */
const GIVE_UP_MS = 120_000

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

/** Someone is typing, or has something else open over the mail: not now. A control's open list too, which would be drawn over the sheet. */
const busy = () => {
  const at = document.activeElement
  return at instanceof HTMLElement && (at.isContentEditable || /^(INPUT|TEXTAREA|SELECT|IFRAME)$/.test(at.tagName)) || document.querySelector('[role="dialog"], [role="alertdialog"], [role="menu"], .desk-popup-list') !== null
}

/** [inFront]: whether the window it is over has the keyboard: another in front, or this one minimised, isn't interrupted. */
export function FornaxOffer({ fetcher = fetch, inFront = () => true }: { readonly fetcher?: typeof fetch; readonly inFront?: () => boolean }) {
  const [due, setDue] = useState(false)
  const pressed = useRef(-Infinity)
  useEffect(() => {
    if (shown()) return
    const timer = setTimeout(() => setDue(true), OFFER_AFTER_MS)
    const onPress = () => void (pressed.current = Date.now())
    document.addEventListener('keydown', onPress, true)
    document.addEventListener('pointerdown', onPress, true)
    return () => {
      clearTimeout(timer)
      document.removeEventListener('keydown', onPress, true)
      document.removeEventListener('pointerdown', onPress, true)
    }
  }, [])
  return due ? <Offer fetcher={fetcher} inFront={inFront} pressed={pressed} onDone={() => setDue(false)} /> : null
}

function Offer({ fetcher, inFront, pressed, onDone }: { readonly fetcher: typeof fetch; readonly inFront: () => boolean; readonly pressed: RefObject<number>; readonly onDone: () => void }) {
  const { status } = useModelsStatus(fetcher)
  const [prefs] = usePreferences()
  const [ticked, setTicked] = useState(true)
  const [open, setOpen] = useState(false)
  // Once open, it stays while the service can't be asked for a moment.
  const { view, install, cancel } = useFornaxInstall(status ? status.stuck === 'not-installed' : open, fetcher)
  const front = useRef(inFront)
  front.current = inFront
  const done = useRef(onDone)
  done.current = onDone
  const { offer, state } = view
  const offered = state === 'offered'
  useEffect(() => {
    if (open || !offered) return
    const show = () => {
      // Shown over another of Mail's windows meanwhile.
      if (shown()) return done.current()
      if (!front.current() || busy() || Date.now() - pressed.current < QUIET_MS) return
      keepShown()
      setOpen(true)
    }
    show()
    const timer = setInterval(show, 2_000)
    return () => clearInterval(timer)
  }, [open, offered, pressed])
  // Fornax4j runs, or something other than none installed keeps it from that. Not running with no reason: not looked for yet, maybe.
  const here = status !== null && (status.state !== 'not-running' || (Boolean(status.stuck) && status.stuck !== 'not-installed'))
  // Open, and nothing to offer any more (Fornax4j came another way): closed for good, not back over the mail later. Not
  // open, and nothing to offer: no more is asked until the window is next opened. NO_INSTALL itself: no answer yet.
  useEffect(() => {
    if (open ? !offer : view === NO_INSTALL ? here : !offered) done.current()
  }, [open, offer, view, here, offered])
  // Nor is it asked for ever when no answer says either: Fornax4j stopped by someone, say, or a service that can't be asked.
  useEffect(() => {
    if (open || offered) return
    const timer = setTimeout(() => done.current(), GIVE_UP_MS)
    return () => clearTimeout(timer)
  }, [open, offered])
  const body = useRef<HTMLDivElement>(null)
  useKeepsFocus(() => body.current?.closest<HTMLElement>('[role="dialog"]') ?? null, state)
  if (!open || !offer) return null
  const model = offeredModel(status)
  // One begun already, here or in another window, is as it was begun.
  const withModel = view.model ?? ticked
  const go = () => install(withModel && model !== null)
  return (
    <Sheet
      open
      onDismiss={onDone}
      title={offered ? 'Install Fornax4j?' : state === 'installed' ? 'Fornax4j is installed' : 'Installing Fornax4j'}
      actions={
        offered ? (
          <Fragment key="offered">
            <Button onClick={once(onDone)}>Not now</Button>
            <Button intent="default" onClick={once(go)}>Install</Button>
          </Fragment>
        ) : state === 'installing' ? (
          <Fragment key="installing">
            <Button onClick={once(cancel)}>Cancel</Button>
            <Button intent="default" onClick={once(onDone)}>Continue in the background</Button>
          </Fragment>
        ) : (
          <Button intent="default" onClick={onDone}>{state === 'installed' ? 'Done' : 'Close'}</Button>
        )
      }
    >
      <div ref={body} className="fornax-install">
        {offered ? (
          <>
            <OfferText offer={offer} model={model} ticked={ticked} onTick={setTicked} />
            {prefs?.summaries === false && <p className="desk-text-small desk-text-muted">Summaries are off until you turn them on in Settings › On-device AI.</p>}
            <p className="desk-text-small desk-text-muted">Mail works without it. You can install it later in Settings › On-device AI.</p>
          </>
        ) : (
          <InstallSteps view={view} model={withModel ? model : null} onRetry={go} />
        )}
      </div>
    </Sheet>
  )
}
