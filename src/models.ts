import { useCallback, useEffect, useState } from 'react'
import { SOURCE } from './source'

/*
 * Mail's local models, as the Mail service finds them (GET /api/models; POST /api/models/check for Start Fornax4j and Check again): whether Fornax4j runs on this computer, and
 * each role's model. The service finds the server itself and never gives the app its address or key.
 */

/** What a local model is for: the service's roles, and what Mail shows of them (an answer, what goes to Quiet). */
export type ModelJob = 'understand' | 'answer' | 'quiet' | 'summary' | 'draft' | 'embed' | 'vision'

/**
 * What the models do with real mail: summaries of long conversations (#12). Each other job is added here by the work that makes it real, and its
 * labels, buttons and settings come with it; until then real mail shows nothing of it, and names no model for it (#103).
 */
export const JOBS_WITH_REAL_MAIL: ReadonlySet<ModelJob> = new Set<ModelJob>(['summary'])

/** Whether a model does this in what is shown: the made-up mailbox shows all that is planned, as if it did. */
export const modelDoes = (job: ModelJob): boolean => SOURCE === 'fake' || JOBS_WITH_REAL_MAIL.has(job)

export type ModelsState = 'running' | 'not-running' | 'needs-update'

export interface RoleStatus {
  readonly role: ModelJob
  /** The model's Fornax4j id: `qwen3-4b`. */
  readonly model: string
  /** Fornax4j's name for it, once it has listed it: "Qwen3 4B Instruct 2507". */
  readonly title: string | null
  /** On this computer for Fornax4j to run; null when not known (no server running). */
  readonly available: boolean | null
  readonly loaded: boolean
}

export interface ModelsStatus {
  readonly state: ModelsState
  readonly version: string | null
  readonly roles: readonly RoleStatus[]
  readonly checked: number
  /** Not running, and why, as far as someone can do something about it (absent from a service from before). */
  readonly stuck?: 'not-installed' | 'too-old' | 'not-started' | 'not-here' | null
  /** Too old: the oldest Fornax4j that will do. */
  readonly needs?: string | null
  /** Mail started the server, with the launcher Fornax4j's install names (absent from a service from before). */
  readonly startedByMail?: boolean
}

/** What each role does, in Settings' words, in the order shown. */
export const ROLE_LABELS: readonly (readonly [ModelJob, string])[] = [
  ['understand', 'Understanding searches'],
  ['summary', 'Summaries'],
  ['draft', 'Drafting replies'],
  ['embed', 'Matching by meaning'],
  ['vision', 'Describing pictures'],
]

/** The status, or null when the service can't say (not reachable, or a service from before models). */
export async function fetchModels(check: boolean, fetcher: typeof fetch = fetch): Promise<ModelsStatus | null> {
  try {
    // Start Fornax4j is a write, as is Check again: it may start Fornax4j, so the app's secret goes with it (app-protocol.cjs).
    const res = await (check ? fetcher('/api/models/check', { method: 'POST' }) : fetcher('/api/models'))
    if (!res.ok) return null
    return (await res.json()) as ModelsStatus
  } catch {
    return null
  }
}

/**
 * The status while shown, asked again every [everyMs] (the service looks for Fornax4j every 30 s), and a check that
 * looks again now, and starts Fornax4j when it is installed and not running. `loaded` is false until the first answer.
 */
export function useModelsStatus(
  fetcher: typeof fetch = fetch,
  everyMs = 10_000,
): { readonly status: ModelsStatus | null; readonly loaded: boolean; readonly checking: boolean; readonly check: () => void } {
  const [status, setStatus] = useState<ModelsStatus | null>(null)
  const [loaded, setLoaded] = useState(false)
  const [checking, setChecking] = useState(false)
  useEffect(() => {
    let live = true
    const ask = () =>
      void fetchModels(false, fetcher).then(s => {
        if (!live) return
        setStatus(s)
        setLoaded(true)
      })
    ask()
    const timer = setInterval(ask, everyMs)
    return () => {
      live = false
      clearInterval(timer)
    }
  }, [fetcher, everyMs])
  const check = useCallback(() => {
    setChecking(true)
    void fetchModels(true, fetcher).then(s => {
      setStatus(s)
      setLoaded(true)
      setChecking(false)
    })
  }, [fetcher])
  return { status, loaded, checking, check }
}

/** A role's model as Settings names it: Fornax4j's name for it, else its id. */
export const modelName = (r: Pick<RoleStatus, 'model' | 'title'>): string => r.title ?? r.model

/** A role's model's state in words, or null when not known. */
export function roleState(r: Pick<RoleStatus, 'available' | 'loaded'>): string | null {
  if (r.available === null) return null
  if (!r.available) return 'Not downloaded'
  return r.loaded ? 'Loaded' : 'Ready'
}
