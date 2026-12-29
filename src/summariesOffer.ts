import { useCallback, useEffect, useState } from 'react'
import { usePreferences } from './accounts'
import { size } from './source'
import { summariesChanged } from './summaryEvents'

/*
 * Summaries, as first run offers them (#706): the switch starts on when Fornax4j says this computer can run the model,
 * and off, with why, when it can't. Nothing is saved or downloaded before Continue.
 */

/** GET /api/models/can-run/summary: what Fornax4j says of the model here, never a guess of Mail's. */
interface CanRun {
  readonly answer: 'yes' | 'no' | 'unknown'
  readonly why: 'gpu' | 'memory' | 'disk' | null
  readonly model: string
  readonly title: string | null
  /** What is still to download, in bytes; 0 once it is here. */
  readonly download: number | null
}

async function askCanRun(): Promise<CanRun | null> {
  try {
    const res = await fetch('/api/models/can-run/summary')
    return res.ok ? ((await res.json()) as CanRun) : null
  } catch {
    return null
  }
}

/** The model, from when it is known; asked again every [everyMs] while it isn't: Fornax4j may be starting still. */
function useCanRun(wanted: boolean, everyMs = 5_000): CanRun | null {
  const [can, setCan] = useState<CanRun | null>(null)
  useEffect(() => {
    if (!wanted) return
    let live = true
    let timer: ReturnType<typeof setTimeout> | undefined
    const ask = async () => {
      const said = await askCanRun()
      if (!live) return
      setCan(said)
      if (said?.answer === 'unknown') timer = setTimeout(() => void ask(), everyMs)
    }
    void ask()
    return () => {
      live = false
      clearTimeout(timer)
    }
  }, [wanted, everyMs])
  return can
}

export interface SummariesOffer {
  /** Shown on though not kept so yet: Continue keeps it. */
  readonly on: boolean
  /** Someone set the switch themselves: nothing changes it for them after. */
  readonly touched: () => void
  /** Under the switch: what Continue downloads, or why it is off. */
  readonly line: string | null
}

/**
 * First run's offer, and what Continue does with it: keeps the setting and has the model downloaded, then null, or why
 * it couldn't be kept. Null at once when there is nothing to keep: the screen then goes as Continue is pressed.
 */
export function useSummariesOffer(): { readonly offer: SummariesOffer; readonly take: () => Promise<string | null> | null } {
  const [prefs, save] = usePreferences()
  const kept = prefs?.summaries
  const can = useCanRun(kept !== undefined)
  const [touched, setTouched] = useState(false)
  const on = kept === false && !touched && can?.answer === 'yes'
  // "Gemma 4 E4B (Q4_0, text only)" by its name alone: the rest is for Settings.
  const model = can ? (can.title?.replace(/\s*\([^()]*\)$/, '') || can.model) : ''
  const toDownload = (kept || on) && can?.answer === 'yes' && !!can.download
  // It goes on in Fornax4j by itself; Settings › On-device AI shows how far it is, and why if it fails.
  const download = () => {
    if (toDownload) void fetch('/api/models/download/summary', { method: 'POST' }).catch(() => undefined)
    return null
  }
  const take = () =>
    !on
      ? download()
      : save({ summaries: true }).then(said => {
          if (said) {
            // Off, as it is kept: Continue again goes on without it.
            setTouched(true)
            return said
          }
          summariesChanged(null)
          return download()
        })
  let line: string | null = null
  if (toDownload) line = `Continue downloads ${model}, ${size(can.download!)}, which writes them. It is kept on this computer, for your other apps too.`
  else if (kept === false && !touched && can?.answer === 'no') line = `${whyNot(can, model)} You can turn summaries on later in Settings › On-device AI.`
  return { offer: { on, touched: useCallback(() => setTouched(true), []), line }, take }
}

function whyNot(can: CanRun, model: string): string {
  switch (can.why) {
    case 'gpu': return 'Off, as this computer has no graphics processor that Fornax4j can use.'
    case 'disk': return `Off, as there isn’t enough room on this computer for ${model}${can.download ? `, ${size(can.download)}` : ''}.`
    default: return `Off, as ${model} needs more memory than this computer has for it.`
  }
}
