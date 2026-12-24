/*
 * The settings that show in two places: their page in Settings, which is their home, and the one look at them on first
 * run (firstLook.tsx). One component each, so both say and do the same.
 */
import { useState } from 'react'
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
  'Shows a company’s verified logo on mail that proves it’s from them. Logos are looked up as mail arrives, never when you open it, so no one can tell when you read it. Turning it off deletes saved logos.'

// The avatars follow the switch at once: turned off, none is asked for, even of the service, from then on; refused, they
// are back, the switch still shown or not.
watchPreferences(({ pictureLookups }) => {
  if (pictureLookups !== undefined) setPictureLookups(pictureLookups)
})

/** The real switch, kept by the Mail service, which does the lookups. */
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
