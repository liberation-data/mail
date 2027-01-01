import { useCallback, useEffect, useRef, useState } from 'react'
import { SOURCE } from './source'
// The one list of Mail's models: the service's own (RoleModels), read here too.
import MANIFEST from '../service/src/main/resources/org/liberationdata/mail/models/models.json'

/*
 * Mail's local models, as the Mail service finds them (GET /api/models; POST /api/models/check for Start Fornax4j and Check again): whether Fornax4j runs on this computer, and
 * each role's model. The service finds the server itself and never gives the app its address or key.
 */

/** What a local model is for: the service's roles, and what Mail shows of them (an answer, what goes to Quiet). */
export type ModelJob = 'understand' | 'answer' | 'quiet' | 'summary' | 'draft' | 'embed' | 'vision'

/**
 * What the models do with real mail: summaries of long conversations (#12), and by the same model a rule over Quiet from the person's words, when they ask (#428, ruleInWords.tsx). Each other job is added here by the work that makes it real, and its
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
  /** Its name to show, as the service gives it: "Qwen3 4B" for those Mail names, else Fornax4j's, once it has listed it. */
  readonly title: string | null
  /** On this computer for Fornax4j to run; null when not known (no server running). */
  readonly available: boolean | null
  readonly loaded: boolean
  /** What it is to download, where known. The three are absent from a service from before Mail could have it downloaded (#687). */
  readonly bytes?: number | null
  /** Being downloaded now, and how far it is, where known. */
  readonly download?: { readonly done: number | null; readonly total: number | null } | null
  /** Why its last download failed. */
  readonly problem?: 'network' | 'no-space' | 'not-genuine' | 'off' | 'failed' | null
}

export interface ModelsStatus {
  readonly state: ModelsState
  readonly version: string | null
  readonly roles: readonly RoleStatus[]
  readonly checked: number
  /** Not running, and why, as far as someone can do something about it (absent from a service from before). */
  readonly stuck?: 'not-installed' | 'too-old' | 'not-started' | 'not-here' | 'all-users' | 'install-moved' | null
  /** Too old: the oldest Fornax4j that will do. */
  readonly needs?: string | null
  /** Mail started the server, with the launcher Fornax4j's install names (absent from a service from before). */
  readonly startedByMail?: boolean
  /** The version of Fornax4j installed, where its install says it (#752). */
  readonly installed?: string | null
  /** The one running is older than the one installed, which Mail uses: Settings offers Restart Fornax4j (#752). */
  readonly restart?: boolean
  /** When `all-users`: the launcher of a Fornax4j installed for all users that no install record names, which Mail can't start (#805). */
  readonly launcher?: string | null
  /** When `install-moved`: where Fornax4j Studio was when it last wrote its install record, since moved or removed (#805). */
  readonly app?: string | null
}

/**
 * The command that starts Fornax4j's server from [launcher], the one installed for all users (#805): by its own path,
 * as fornax-api never looks on PATH, where another fornax could come first. Without one, the command's name.
 */
export const serverCommand = (launcher: string | null | undefined): string => `${launcher || 'fornax'} server`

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
  // Start Fornax4j is a write, as is Check again: it may start Fornax4j, so the app's secret goes with it (app-protocol.cjs).
  return statusOf(check ? fetcher('/api/models/check', { method: 'POST' }) : fetcher('/api/models'))
}

async function statusOf(asked: Promise<Response>): Promise<ModelsStatus | null> {
  try {
    const res = await asked
    if (!res.ok) return null
    return (await res.json()) as ModelsStatus
  } catch {
    return null
  }
}

/** Whether a model is being downloaded. */
const downloads = (s: ModelsStatus | null) => s?.roles.some(r => r.download) ?? false

/** What Settings shows of the models, and does. */
export interface Models {
  readonly status: ModelsStatus | null
  readonly loaded: boolean
  readonly checking: boolean
  readonly check: () => void
  /** Has [role]'s model downloaded, or stops that; done once Fornax4j has answered, which may take some seconds. */
  readonly download: (role: ModelJob, cancel?: boolean) => Promise<void>
}

/**
 * The status while shown, asked again every [everyMs] (the service looks for Fornax4j every 30 s), or every
 * [downloadMs], Fornax4j asked anew, while a model downloads; and a check that looks again now, and starts Fornax4j when
 * it is installed and not running. `loaded` is false until the first answer.
 */
export function useModelsStatus(
  fetcher: typeof fetch = fetch,
  everyMs = 10_000,
  downloadMs = 1_000,
): Models {
  const [status, setStatus] = useState<ModelsStatus | null>(null)
  const [loaded, setLoaded] = useState(false)
  const [checking, setChecking] = useState(false)
  // Counts what was pressed: an answer to a question from before that, come late, is let go.
  const pressed = useRef(0)
  const downloading = downloads(status)
  useEffect(() => {
    let live = true
    // One at a time: a service slow to answer isn't asked again each second meanwhile.
    let asking = false
    const ask = () => {
      if (asking) return
      asking = true
      const then = pressed.current
      void statusOf(fetcher(downloading ? '/api/models?check=1' : '/api/models')).then(s => {
        asking = false
        if (!live || then !== pressed.current) return
        setStatus(s)
        setLoaded(true)
      })
    }
    // While one downloads the status was just had.
    if (!downloading) ask()
    const timer = setInterval(ask, downloading ? downloadMs : everyMs)
    return () => {
      live = false
      clearInterval(timer)
    }
  }, [fetcher, everyMs, downloadMs, downloading])
  const press = useCallback(async (asked: Promise<ModelsStatus | null>) => {
    const mine = ++pressed.current
    const s = await asked
    if (mine !== pressed.current) return
    setStatus(s)
    setLoaded(true)
  }, [])
  const check = useCallback(() => {
    setChecking(true)
    void press(fetchModels(true, fetcher)).then(() => setChecking(false))
  }, [press, fetcher])
  const download = useCallback(
    (role: ModelJob, cancel = false) => press(statusOf(fetcher(`/api/models/download/${role}`, { method: cancel ? 'DELETE' : 'POST' }))),
    [press, fetcher],
  )
  return { status, loaded, checking, check, download }
}

/** What Mail asks a model to do, as the service has it (RoleModels): a job shown is one of these, or reads a search ('understand'). */
export type Role = 'understand' | 'summary' | 'draft' | 'embed' | 'vision'

/** Each role's model, by its Fornax4j id: models.json, as the service uses it unless preferences.json says otherwise. */
export const ROLE_MODELS: Readonly<Record<Role, string>> = MANIFEST.roles

/** Each model's name as people say it ("Gemma 4 E4B", "Qwen3-VL 4B"), by its Fornax4j id: models.json. */
const NAMES: Readonly<Record<string, string>> = MANIFEST.names

/** The role whose model does [job]: an answer and what goes to Quiet are read by the one that reads a search. */
const roleOf = (job: ModelJob): Role => (job === 'answer' || job === 'quiet' ? 'understand' : job)

/** The name of the model that does [job], as Mail names it wherever it says what a model did. */
export const jobModelName = (job: ModelJob): string => {
  const id = ROLE_MODELS[roleOf(job)]
  return NAMES[id] ?? id
}

/**
 * A role's model as Settings names it: Mail's name for the models it names (Fornax4j's titles come from the model's file,
 * "Qwen3Vl 4b Instruct"), else the name the service gave, else its id.
 */
export const modelName = (r: Pick<RoleStatus, 'model' | 'title'>): string => NAMES[r.model.toLowerCase()] ?? r.title ?? r.model

/** A role's model's state in words, or null when not known. */
export function roleState(r: Pick<RoleStatus, 'available' | 'loaded' | 'download'>): string | null {
  if (r.download) return 'Downloading'
  if (r.available === null) return null
  if (!r.available) return 'Not downloaded'
  return r.loaded ? 'Loaded' : 'Ready'
}
