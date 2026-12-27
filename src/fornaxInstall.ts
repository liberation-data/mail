import { useCallback, useEffect, useRef, useState } from 'react'

/*
 * Installing Fornax4j from Mail (#31): the offer, and how far the install is, as the Mail service has them
 * (/api/models/install). The service downloads and checks it, with Fornax4j's own installer; this only asks and shows.
 */

export interface InstallOffer {
  readonly version: string
  readonly downloadBytes: number
  readonly diskBytes: number
  /** Where it goes: in the person's own folder. */
  readonly folder: string
}

export type InstallPhase = 'downloading' | 'verifying' | 'unpacking' | 'switching'
export type InstallRefusal = 'network' | 'not-genuine' | 'no-space' | 'unsupported' | 'managed-elsewhere' | 'failed'

export interface InstallView {
  /** `none`: nothing to offer (one runs already, or this Mail can install none). `refused` with an offer: the install failed, and can be tried again. */
  readonly state: 'none' | 'offered' | 'installing' | 'installed' | 'refused'
  readonly offer: InstallOffer | null
  readonly phase: InstallPhase | null
  readonly done: number | null
  readonly total: number | null
  readonly refusal: InstallRefusal | null
  /** Whether the model for summaries comes with the install begun, whichever window began it; null when none was. */
  readonly model: boolean | null
}

export const NO_INSTALL: InstallView = { state: 'none', offer: null, phase: null, done: null, total: null, refusal: null, model: null }

/** The view the service answers with; null when it couldn't be asked, or refused. */
async function viewOf(asked: Promise<Response>): Promise<InstallView | null> {
  try {
    const res = await asked
    return res.ok ? { ...NO_INSTALL, ...((await res.json()) as InstallView) } : null
  } catch {
    return null
  }
}

export interface Install {
  readonly view: InstallView
  /** Installs what is offered, and with [model] then the model for summaries. */
  readonly install: (model: boolean) => void
  readonly cancel: () => void
}

/**
 * The offer while [wanted] (no server found): asked for once, then every [everyMs] while an install runs, as another
 * window may have started it. A service from before this answers with neither, and nothing is offered.
 */
export function useFornaxInstall(wanted: boolean, fetcher: typeof fetch = fetch, everyMs = 500): Install {
  const [view, setView] = useState(NO_INSTALL)
  // What was asked last is what is shown: an answer to an earlier question, come late, is let go.
  const asked = useRef(0)
  const go = useCallback(
    async (answer: Promise<Response>) => {
      const mine = ++asked.current
      const got = await viewOf(answer)
      if (got && mine === asked.current) setView(got)
      return got
    },
    [],
  )
  const look = useCallback(() => go(fetcher('/api/models/install')), [go, fetcher])
  useEffect(() => {
    if (wanted) void look()
    return () => void asked.current++
  }, [wanted, look])
  const installing = view.state === 'installing'
  useEffect(() => {
    if (!installing) return
    // One at a time: each look lets the one before go, and a service slow to answer would never be heard.
    let asking = false
    const timer = setInterval(() => {
      if (asking) return
      asking = true
      void look().then(() => (asking = false))
    }, everyMs)
    return () => clearInterval(timer)
  }, [installing, look, everyMs])
  const version = view.offer?.version
  const install = useCallback((model: boolean) => {
    if (!version) return
    void go(fetcher('/api/models/install', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ version, model }) })).then(got => {
      // Not on offer any more: what is, now.
      if (!got) void look()
    })
  }, [go, look, fetcher, version])
  const cancel = useCallback(() => void go(fetcher('/api/models/install', { method: 'DELETE' })), [go, fetcher])
  return { view: wanted || installing || view.state === 'installed' ? view : NO_INSTALL, install, cancel }
}
