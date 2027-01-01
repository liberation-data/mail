/*
 * First run's second step (#496): what Mail does unless told otherwise, on one screen, once. Each line is a setting with
 * its switch, the same one as in Settings, its home; nothing has to be answered, and Continue goes on to the mail. Summaries
 * alone may show on before they are kept so, where this computer can run their model (summariesOffer.ts): Continue keeps it.
 */
import { useEffect, useRef, useState, useSyncExternalStore } from 'react'
import { Button } from '@liberation-data/desk/react'
import { ComputerContactsSetting } from './accountsView'
import { hasSignIn, useAccounts } from './accounts'
import { FirstRunPicture } from './firstRunPicture'
import { LoadPictures, MailSounds, ServicePictureLookups, ServiceSummaries } from './settingsRows'
import { useSummariesOffer } from './summariesOffer'
import { AutomaticUpdates } from './updatesView'

/** Kept in the page's storage on this computer after Continue. */
const KEY = 'mail.firstLook'
/**
 * Which screen was seen. With a new number everyone sees it once more, for a setting that is theirs to decide: 2 has the
 * switch for asking Gravatar and DuckDuckGo (#557). The first was kept as `seen`.
 */
const SEEN = 'seen 2'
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

function keepSeen(): void {
  now = SEEN
  try {
    localStorage.setItem(KEY, SEEN)
  } catch {
    // Storage refused: see [now].
  }
  for (const l of listeners) l()
}

/** Whether the screen is still to be seen, and what Continue does. */
export function useFirstLook(): { readonly due: boolean; readonly done: () => void } {
  const kept = useSyncExternalStore(
    l => {
      listeners.add(l)
      return () => listeners.delete(l)
    },
    state,
    () => SEEN,
  )
  return { due: isDue(kept), done: keepSeen }
}

const isDue = (kept: string | null) => kept !== SEEN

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
  const summaries = useSummariesOffer(state() !== null)
  const [taking, setTaking] = useState(false)
  const [error, setError] = useState<string | null>(null)
  const quiet = useAccounts()?.accounts.some(a => hasSignIn(a) && a.provider !== 'imap' && a.provider !== 'microsoft') ?? false
  // Return is Continue (HIG §8), and nothing has moved to show the button. Not while the keyboard is in another window: a
  // draft opened again at start, or Settings, where the account may have been added.
  useEffect(() => {
    const at = document.activeElement
    if (!at || at === document.body || at.contains(go.current)) go.current?.focus({ preventScroll: true })
    // Again once Continue couldn't keep something: the button lost the keyboard while it was disabled.
  }, [taking])
  return (
    <section className="first-look" aria-labelledby="first-look-title">
      <div className="first-look-scroll">
        <FirstRunPicture title="Liberation Mail" />
        <div className="first-look-column">
          <div className="first-look-title">
            <h2 id="first-look-title">What Mail does by default</h2>
            <p>Change anything here now, or later in Settings.</p>
          </div>
          <div className="settings-rows">
            <ComputerContactsSetting />
            <LoadPictures />
            <ServicePictureLookups />
            <ServiceSummaries
              offer={{
                ...summaries.offer,
                // What Continue couldn't keep is out of date then, and hides what it does now.
                touched: () => {
                  setError(null)
                  summaries.offer.touched()
                },
              }}
            />
            <AutomaticUpdates />
            <MailSounds />
          </div>
          {quiet && <p className="desk-text-small desk-text-muted">Newsletters and notifications go to Quiet in the sidebar instead of your Inbox, as Gmail sorts them.</p>}
        </div>
      </div>
      <div className="first-look-foot">
        {error && <p className="signin-status bad" role="alert">{error}</p>}
        {!error && summaries.offer.does && <p id="first-look-does" className="desk-text-small desk-text-muted">{summaries.offer.does}</p>}
        <Button
          ref={go}
          intent="default"
          aria-describedby={!error && summaries.offer.does ? 'first-look-does' : undefined}
          disabled={taking}
          onClick={() => {
            const kept = summaries.take()
            if (!kept) return onContinue()
            setTaking(true)
            void kept.then(said => {
              setTaking(false)
              setError(said)
              if (!said) onContinue()
            })
          }}
        >
          Continue
        </Button>
      </div>
    </section>
  )
}
