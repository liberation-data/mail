/*
 * The settings that show in two places: their page in Settings, which is their home, and the one look at them on first
 * run (firstLook.tsx). One component each, so both say and do the same.
 */
import { useState } from 'react'
import type { ReactNode } from 'react'
import { Button, SoundsToggle, Toggle } from '@liberation-data/desk/react'
import { summariesAgain, usePreferences, watchPreferences } from './accounts'
import { setLoadImages, useLoadImages } from './readingPrefs'
import { sounds } from './sounds'
import type { SummariesOffer } from './summariesOffer'
import { summariesChanged } from './summaryEvents'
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

/** What Ask Gravatar and DuckDuckGo for pictures does, and what each learns: turning it on is the person's consent to that. */
export const PICTURE_SERVICES_HELP =
  'Shows more senders’ pictures. Gravatar learns who has written to you; DuckDuckGo learns only the domains they write from. Turning it off deletes the pictures they gave.'

// The avatars follow the switch at once: turned off, none is asked for, even of the service, from then on; refused, they
// are back, the switch still shown or not.
watchPreferences(({ pictureLookups }) => {
  if (pictureLookups !== undefined) setPictureLookups(pictureLookups)
})

/** The switch for asking them: with no sender pictures looked up at all, there is nothing for it to change. */
export function PictureServices({ checked, onChange, lookups }: { readonly checked: boolean; readonly onChange: (on: boolean) => void; readonly lookups: boolean }) {
  return <Toggle checked={lookups && checked} onChange={onChange} disabled={!lookups} label="Ask Gravatar and DuckDuckGo for pictures" description={PICTURE_SERVICES_HELP} />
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
          checked={prefs.pictureServices}
          onChange={on => void save({ pictureServices: on }).then(setError)}
          lookups={kept}
        />
      )}
      {error && <p className="signin-status bad" role="alert">{error}</p>}
    </>
  )
}

/** Summarise long conversations as Settings › On-device AI shows it: the switch, and Write summaries again for its section's title line. */
export interface SummariesSetting {
  /** The switch, and what came of a change: shown in the section. */
  readonly setting: ReactNode
  /** Write summaries again, while they are on: on the section's title line, as it acts on all of them (HIG §2). */
  readonly actions: ReactNode | null
}

/** What the switch does, under its section in Settings › On-device AI, which says where Mail's AI runs. */
const IN_SETTINGS = 'Recent conversations are summarised ahead of time, and older ones when you open them. Turning it off deletes the summaries.'
/** The same, on the first look, where nothing else says where. */
const FIRST_LOOK = 'Summaries are written on this computer, and your mail doesn’t leave it. Recent conversations get one ahead of time while Fornax4j is running, and older ones when you open them. Turning it off deletes the summaries.'

/**
 * Settings › On-device AI › Summarise long conversations: the real switch, kept by the Mail service, which has them
 * written, and Write summaries again (#739). Null from a service from before the setting, which has none to change.
 */
export function useServiceSummaries(description = IN_SETTINGS, offer?: SummariesOffer): SummariesSetting | null {
  const [prefs, save] = usePreferences()
  const [error, setError] = useState<string | null>(null)
  const kept = prefs?.summaries
  const [again, setAgain] = useState<'asking' | 'done' | null>(null)
  if (!prefs || kept === undefined) return null
  return {
    setting: (
      <>
        <div className="setting-with-note">
          <Toggle
            checked={kept || (offer?.on ?? false)}
            onChange={(on: boolean) => {
              setAgain(null)
              offer?.touched()
              // Shown on by the offer, and never kept so: nothing to change.
              if (on === kept) return
              void save({ summaries: on }).then(said => {
                setError(said)
                // The conversation open shows its summary, or none, from now.
                summariesChanged(null)
              })
            }}
            label="Summarise long conversations"
            description={description}
          />
          {/* There from the start, empty, as a screen reader speaks only what changes in it: the switch may go on by itself, late. */}
          {offer && (
            <p className="desk-text-small desk-text-muted" role="status">
              {offer.on && <span className="visually-hidden">Summarise long conversations is on. </span>}
              {offer.line}
            </p>
          )}
        </div>
        {kept && again === 'done' && <p className="desk-text-small desk-text-muted" role="status">The old summaries were deleted. Recent conversations get new ones in the background, and others when you open them.</p>}
        {error && <p className="signin-status bad" role="alert">{error}</p>}
      </>
    ),
    actions: kept ? (
      <Button
        size="small"
        disabled={again === 'asking'}
        onClick={() => {
          setAgain('asking')
          void summariesAgain().then(said => {
            setError(said)
            setAgain(said ? null : 'done')
            summariesChanged(null)
          })
        }}
      >
        Write summaries again
      </Button>
    ) : null,
  }
}

/**
 * The switch on the first look (#719), with no section round it: there it says where summaries are written, as
 * Settings › On-device AI says once for all of Mail's AI; and what it [offer]s of them there (#706).
 */
export function ServiceSummaries({ offer }: { readonly offer?: SummariesOffer }) {
  return useServiceSummaries(FIRST_LOOK, offer)?.setting ?? null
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
