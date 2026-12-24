/*
 * First run's second step (#496): what Mail does unless told otherwise, on one screen, once. Each line is a setting with
 * its switch, the same one as in Settings, its home; nothing has to be answered, and Continue goes on to the mail.
 */
import { useEffect, useRef, useSyncExternalStore } from 'react'
import { Button } from '@liberation-data/desk/react'
import { ComputerContactsSetting } from './accountsView'
import { hasSignIn, useAccounts } from './accounts'
import { FirstRunPicture } from './firstRunPicture'
import { LoadPictures, MailSounds, ServicePictureLookups } from './settingsRows'
import { AutomaticUpdates } from './updatesView'

/** Whether people who had accounts before there was this screen see it too, once: what Mail does by default has changed since they came. */
const FOR_THOSE_BEFORE = true

/** Kept in the page's storage on this computer: `due` once someone signs in for the first time, `seen` after Continue. */
const KEY = 'mail.firstLook'
const listeners = new Set<() => void>()
/** As this page knows it, for when storage is refused: then it is asked once each start, not each time the window opens. */
let now: string | null = null

function state(): string | null {
  if (now) return now
  try {
    return localStorage.getItem(KEY)
  } catch {
    return null
  }
}

function keep(value: 'due' | 'seen'): void {
  now = value
  try {
    localStorage.setItem(KEY, value)
  } catch {
    // Storage refused: see [now].
  }
  for (const l of listeners) l()
}

/** No account is signed in: the first look is to come, unless it has been. */
export function firstLookToCome(): void {
  if (state() === null) keep('due')
}

/** Whether the screen is still to be seen, and what Continue does. */
export function useFirstLook(): { readonly due: boolean; readonly done: () => void } {
  const kept = useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    state,
    () => 'seen',
  )
  return { due: isDue(kept), done: () => keep('seen') }
}

const isDue = (kept: string | null) => kept === 'due' || (kept === null && FOR_THOSE_BEFORE)

/**
 * The desktop app's window is small, in the middle of the screen, while first run shows, and fills it as the mail comes
 * (electron/start-up.cjs, firstRunWindow). Called as the page starts, before it paints, so the window never shows large first.
 */
export function sizeWindow(): void {
  const tell = () => (globalThis as { mailNative?: { firstRun?: (first: boolean) => void } }).mailNative?.firstRun?.(isDue(state()))
  tell()
  listeners.add(tell)
}

export function FirstLook({ onContinue }: { readonly onContinue: () => void }) {
  const go = useRef<HTMLButtonElement>(null)
  const quiet = useAccounts()?.accounts.some(a => hasSignIn(a) && a.provider !== 'imap' && a.provider !== 'microsoft') ?? false
  // Return is Continue (HIG §8), and nothing has moved to show the button. Not while the keyboard is in another window: a
  // draft opened again at start, or Settings, where the account may have been added.
  useEffect(() => {
    const at = document.activeElement
    if (!at || at === document.body || at.contains(go.current)) go.current?.focus({ preventScroll: true })
  }, [])
  return (
    <section className="first-look" aria-labelledby="first-look-title">
      <div className="first-look-scroll">
        <FirstRunPicture id="first-look-title" title="What Mail does by default" />
        <div className="first-look-column">
          <p>Mail is ready to use as it is. Change anything here now, or later in Settings.</p>
          <div className="settings-rows">
            <ComputerContactsSetting />
            <LoadPictures />
            <ServicePictureLookups />
            <AutomaticUpdates />
            <MailSounds />
          </div>
          {quiet && <p className="desk-text-small desk-text-muted">Newsletters and notifications go to Quiet in the sidebar instead of your Inbox, as Gmail sorts them.</p>}
        </div>
      </div>
      <div className="first-look-foot">
        <Button ref={go} intent="default" onClick={onContinue}>
          Continue
        </Button>
      </div>
    </section>
  )
}
