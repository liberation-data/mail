/*
 * The settings that show in two places: their page in Settings, which is their home, and the one look at them on first
 * run (firstLook.tsx). One component each, so both say and do the same.
 */
import { useEffect, useRef, useState } from 'react'
import { SoundsToggle, Toggle } from '@liberation-data/desk/react'
import { usePreferences, watchPreferences } from './accounts'
import { setLoadImages, useLoadImages } from './readingPrefs'
import { sounds } from './sounds'
import { setPictureLookups } from './ui'

/** Settings › Privacy › Load pictures from the web. */
export function LoadPictures() {
  const loadImages = useLoadImages()
  return (
    <Toggle
      checked={loadImages}
      onChange={setLoadImages}
      label="Load pictures from the web"
      description="In every message, without asking. Senders can tell when you open their mail, from their pictures being fetched."
    />
  )
}

/** What Look up sender pictures does, said under the switch. */
export const PICTURE_LOOKUPS_HELP =
  'Shows a company’s verified logo on mail that proves it’s from them. Logos are looked up as mail arrives, never when you open it, so no one can tell when you read it. Turning it off deletes saved pictures.'

/** What Ask Gravatar and DuckDuckGo for pictures does, and what turning it off protects. */
export const PICTURE_SERVICES_HELP =
  'For senders without a verified logo: a person’s picture from Gravatar, or else the icon of their website from DuckDuckGo. They learn who has written to you, but not when you read it. Turning it off keeps that from them, and deletes their pictures.'

// The avatars follow the switch at once: turned off, none is asked for, even of the service, from then on; refused, they
// are back, the switch still shown or not.
watchPreferences(({ pictureLookups }) => {
  if (pictureLookups !== undefined) setPictureLookups(pictureLookups)
})

/** The switch for asking them: with no sender pictures looked up at all, there is nothing for it to change. */
export function PictureServices({ checked, onChange, lookups }: { readonly checked: boolean; readonly onChange: (on: boolean) => void; readonly lookups: boolean }) {
  return <Toggle checked={lookups && checked} onChange={onChange} disabled={!lookups} label="Ask Gravatar and DuckDuckGo for pictures" description={PICTURE_SERVICES_HELP} />
}

/** Kept in the page's storage on this computer once the switch is never to be turned on by itself: it was pressed, whatever came of it; or on first run it wasn't shown, or was shown off. */
const LEFT_OFF = 'mail.pictureServices'
let left = false

function leftOff(): boolean {
  try {
    return left || localStorage.getItem(LEFT_OFF) !== null
  } catch {
    return left
  }
}

function leaveOff(): void {
  left = true
  try {
    localStorage.setItem(LEFT_OFF, 'left')
  } catch {
    // Storage refused: known until the page closes.
  }
}

/**
 * On unless turned off, but only once there has been the chance to: the service asks them nothing before it is told
 * here that first run's look at the settings is behind ([seen]). Never after the switch was pressed: a press to turn it
 * off that wasn't saved must not end in its being on. Gives what to call at that look's Continue: pressed before the
 * service's settings came, there was no switch to see, so it stays off until it is turned on in Settings.
 */
export function usePictureServicesOnceSeen(seen: boolean): () => void {
  const [prefs, save] = usePreferences()
  const told = useRef(false)
  const unset = prefs?.pictureServices === null
  const noLookups = prefs?.pictureLookups === false
  useEffect(() => {
    if (!seen || !unset || told.current || leftOff()) return
    // Shown off and unavailable with all sender pictures off: turning those on later doesn't turn this on with them.
    if (noLookups) return leaveOff()
    // Once a start: refused, it stays unset, so nothing is asked, and it is tried at the next.
    told.current = true
    void save({ settingsSeen: true })
  }, [seen, unset, noLookups, save])
  return () => {
    if (!prefs) leaveOff()
  }
}

/** The real switches, kept by the Mail service, which does the lookups. */
export function ServicePictureLookups() {
  const [prefs, save] = usePreferences()
  const [error, setError] = useState<string | null>(null)
  const kept = prefs?.pictureLookups
  // A service from before the setting has none to change.
  if (!prefs || kept === undefined) return null
  return (
    <>
      <Toggle
        checked={kept}
        onChange={(on: boolean) => void save({ pictureLookups: on }).then(setError)}
        label="Look up sender pictures"
        description={PICTURE_LOOKUPS_HELP}
      />
      {prefs.pictureServices !== undefined && (
        <PictureServices
          // Never set, it is as good as off where it won't be turned on by itself.
          checked={prefs.pictureServices ?? !leftOff()}
          onChange={on => {
            leaveOff()
            void save({ pictureServices: on }).then(setError)
          }}
          lookups={kept}
        />
      )}
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </>
  )
}

/** Settings › Sounds. */
export function MailSounds() {
  return (
    <SoundsToggle
      fx={sounds}
      label="Play sounds for new and sent mail"
      description="One when new mail reaches the Inbox, another when a message you sent has gone. Mail in Quiet makes no sound."
    />
  )
}
