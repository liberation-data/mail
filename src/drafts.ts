/*
 * Drafts (#42): each Compose window's message, saved to Mail's own store a second after typing stops and at once when
 * the window closes or Mail quits, so a restart loses nothing. Drafts that were open come back in Compose windows at
 * start; the rest are listed in Drafts. Nothing leaves the computer: the service keeps them in its store
 * (owner-only), never in Gmail's or an IMAP server's Drafts.
 *
 * A draft goes when its message has been sent (the service forgets it as the send succeeds; `forget` here), on
 * Discard, and when its window closes with nothing in it. A send that fails keeps it.
 */
import { useSyncExternalStore } from 'react'
import type { ComposeMode } from './compose'
import { SOURCE } from './source'

export interface Draft {
  readonly id: string
  /** The address it goes from; null when none is chosen yet. */
  readonly account: string | null
  readonly kind: ComposeMode
  /** Compose's route when it was opened ("reply:<thread>"), so it opens again as the same reply or forward. */
  readonly route: string
  /** The conversation it answers or forwards, and the message it answers. */
  readonly threadId: string | null
  readonly inReplyTo: string | null
  readonly to: string
  readonly cc: string
  readonly bcc: string
  readonly subject: string
  /** The body as the editor keeps it. */
  readonly html: string
  /** Files added, by the ids of files Mail already holds. */
  readonly attachments: readonly string[]
  /** The send id Compose made, once Send has been pressed (null before): a send after a restart is then a retry, so it goes once. */
  readonly sendId: string | null
  /** In a Compose window (or waiting in the Outbox): opened again at start. False: listed in Drafts. */
  readonly open: boolean
  /** When it was last saved, epoch ms (the service's clock). */
  readonly modifiedAt: number
}

/** Where drafts are kept: the service, or (the made-up mail, and tests) memory. */
export interface DraftBackend {
  list(): Promise<Draft[]>
  /** The draft as kept, or null if it wasn't (the service refused it, or couldn't be reached). */
  save(draft: Draft): Promise<Draft | null>
  remove(id: string): Promise<void>
}

/** The Mail service's drafts (GET /api/drafts, PUT and DELETE /api/drafts/<id>). */
export function serviceBackend(fetcher: typeof fetch = fetch): DraftBackend {
  const url = (id: string) => `/api/drafts/${encodeURIComponent(id)}`
  return {
    async list() {
      const res = await fetcher('/api/drafts')
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      return ((await res.json()) as { drafts: Draft[] }).drafts
    },
    async save(draft) {
      try {
        // keepalive: a save made as the page goes (pagehide) still reaches the service.
        const body = JSON.stringify(draft)
        const res = await fetcher(url(draft.id), { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body, keepalive: body.length < 60_000 })
        return res.ok ? ((await res.json()) as Draft) : null
      } catch {
        return null
      }
    },
    async remove(id) {
      try {
        await fetcher(url(id), { method: 'DELETE', headers: { 'Content-Type': 'application/json' } })
      } catch {
        // The service is away: the draft is found again at the next start, and can be deleted then.
      }
    },
  }
}

/** Drafts kept in memory only, gone with the page: the made-up mail's, and the tests'. */
export function memoryBackend(now = () => Date.now()): DraftBackend & { readonly kept: Map<string, Draft> } {
  const kept = new Map<string, Draft>()
  return {
    kept,
    list: async () => [...kept.values()].sort((a, b) => b.modifiedAt - a.modifiedAt),
    save: async d => {
      const saved = { ...d, modifiedAt: now() }
      kept.set(d.id, saved)
      return saved
    },
    remove: async id => {
      kept.delete(id)
    },
  }
}

/** How long after the last change a draft is saved. */
export const SAVE_AFTER_MS = 1000

/** Nothing written in it: no one to send to, no subject, no words, no files. */
export const isBlank = (d: Pick<Draft, 'to' | 'cc' | 'bcc' | 'subject' | 'html' | 'attachments'>): boolean =>
  !d.to.trim() && !d.cc.trim() && !d.bcc.trim() && !d.subject.trim() && !d.attachments.length && !textOf(d.html).trim()

/** The words of a draft's HTML, for its row in Drafts and to tell whether it is blank. */
export function textOf(html: string): string {
  return html
    .replace(/<(br|\/p|\/div|\/li|\/blockquote)\b[^>]*>/gi, ' ')
    .replace(/<[^>]*>/g, '')
    .replace(/&nbsp;/g, ' ')
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&amp;/g, '&')
    .replace(/\s+/g, ' ')
    .trim()
}

/**
 * Tries a kept draft's message has had: one when Send was pressed for it (only then does it carry a send id), so
 * sending it again after a restart is a retry, which the service looks for before sending (the earlier try may have
 * gone, its answer lost); none otherwise.
 */
export const triesBefore = (d: Pick<Draft, 'sendId'> | undefined): number => (d?.sendId ? 1 : 0)

/**
 * The message a reply answers: the one it answered when it was written (`before`: kept with its draft, or in its
 * Outbox entry), else the conversation's as it is `now`. So a reply opened again goes as the reply it was, though its
 * conversation isn't loaded or has had a newer message since.
 */
export const answers = (before: string | null | undefined, now: string | undefined): string | null => before ?? now ?? null

/**
 * Compose's draft as it is when read (saved): the fields of its last render, and what changes without one, read then:
 * the body as the editor holds it (typing in it doesn't re-render Compose) and the send id once Send is pressed (Send
 * saves the draft before anything renders again).
 */
export const liveDraft =
  (fields: { readonly current: Omit<Draft, 'html' | 'sendId'> }, live: () => Pick<Draft, 'html' | 'sendId'>) =>
  (): Draft => ({ ...fields.current, ...live() })

/** The drafts of one app: the list, and each window's saves. Made separately in tests, with their own backend and clock. */
export function createDrafts({ backend, delay = SAVE_AFTER_MS }: { backend: DraftBackend; delay?: number }) {
  let items: readonly Draft[] = []
  const listeners = new Set<() => void>()
  /** Each draft's change not yet saved: how to read it as it is now. */
  const pending = new Map<string, () => Draft>()
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  /** Each draft's saves and removal, one after another, so an older save never lands after a newer one or a removal. */
  const chains = new Map<string, Promise<unknown>>()
  /** Drafts discarded or sent: a save still to come for one is dropped. */
  const gone = new Set<string>()
  /** Windows closing, each draft's last step: run a moment later, unless the window comes back (React's StrictMode remounts). */
  const closings = new Map<string, { readonly timer: ReturnType<typeof setTimeout>; readonly run: () => void }>()
  const runClosings = () => {
    for (const [id, c] of [...closings]) {
      clearTimeout(c.timer)
      closings.delete(id)
      c.run()
    }
  }

  const set = (next: readonly Draft[]) => {
    items = next
    listeners.forEach(l => l())
  }
  const put = (d: Draft) => set([d, ...items.filter(x => x.id !== d.id)].sort((a, b) => b.modifiedAt - a.modifiedAt))
  const drop = (id: string) => items.some(d => d.id === id) && set(items.filter(d => d.id !== id))
  const chain = <T>(id: string, step: () => Promise<T>): Promise<T> => {
    const next = (chains.get(id) ?? Promise.resolve()).then(step, step)
    chains.set(id, next)
    void next.finally(() => chains.get(id) === next && chains.delete(id))
    return next
  }

  const save = (id: string): Promise<void> => {
    clearTimeout(timers.get(id))
    timers.delete(id)
    const read = pending.get(id)
    pending.delete(id)
    if (!read || gone.has(id)) return chains.get(id)?.then(() => {}) ?? Promise.resolve()
    const draft = read()
    // Shown at once, the service's time following once it is kept.
    put({ ...draft, modifiedAt: Math.max(draft.modifiedAt, Date.now()) })
    return chain(id, async () => {
      if (gone.has(id)) return
      const kept = await backend.save(draft)
      if (kept && !gone.has(id)) put(kept)
    })
  }

  /** Discard: the draft deleted, with any save still to come. */
  const remove = (id: string): Promise<void> => {
    gone.add(id)
    clearTimeout(timers.get(id))
    timers.delete(id)
    pending.delete(id)
    drop(id)
    return chain(id, () => backend.remove(id))
  }

  return {
    get items() {
      return items
    },
    get: (id: string): Draft | undefined => items.find(d => d.id === id),
    /** The drafts kept, read once at start (and again if asked). */
    async load(): Promise<readonly Draft[]> {
      const list = await backend.list()
      // A draft changed here since is newer than what was read.
      set([...list.filter(d => !pending.has(d.id) && !gone.has(d.id) && !items.some(x => x.id === d.id)), ...items].sort((a, b) => b.modifiedAt - a.modifiedAt))
      return items
    },
    /** A change to a draft: it is saved `delay` after the last one, as `read` gives it then. */
    change(id: string, read: () => Draft) {
      gone.delete(id)
      pending.set(id, read)
      clearTimeout(timers.get(id))
      timers.set(id, setTimeout(() => void save(id), delay))
    },
    /** Saves a draft's change now (its window closing, a send): resolves once it is kept. */
    flush: (id: string) => save(id),
    /** Every change not yet saved, now (Mail quitting, the page going): resolves once all are kept. */
    flushAll(): Promise<void> {
      runClosings()
      return Promise.all([...new Set([...pending.keys(), ...chains.keys()])].map(id => save(id))).then(() => {})
    },
    /** A window showing the draft has opened: listed as open at once, and a closing of it just before is called off. */
    opened(id: string) {
      const c = closings.get(id)
      if (c) clearTimeout(c.timer)
      closings.delete(id)
      const d = items.find(x => x.id === id)
      if (d && !d.open) put({ ...d, open: true })
    },
    /** Its window has closed: `run` (keep it, or delete it) a moment later, unless the window opens again first. */
    closing(id: string, run: () => void) {
      const c = closings.get(id)
      if (c) clearTimeout(c.timer)
      closings.set(id, {
        run,
        timer: setTimeout(() => {
          closings.delete(id)
          run()
        }, 0),
      })
    },
    /** Whether a change waits to be saved. */
    get dirty(): boolean {
      return pending.size > 0
    },
    remove,
    /**
     * Its message was sent: forgotten here. The service forgot it as the send succeeded; it is asked again, as a
     * service from before drafts, or the made-up mail's memory, wouldn't have.
     */
    sent: remove,
    subscribe(listener: () => void) {
      listeners.add(listener)
      return () => {
        listeners.delete(listener)
      }
    },
  }
}

export type Drafts = ReturnType<typeof createDrafts>

/** The Compose route that opens a kept draft. */
export const draftRoute = (id: string) => `draft:${id}`
export const draftIdOf = (route: string): string | null => (route.startsWith('draft:') ? route.slice(6) || null : null)

/** Drafts not in a window: what the Drafts place lists, an account's only when one is shown. */
export const closedDrafts = (list: readonly Draft[], account: string | null): readonly Draft[] =>
  list.filter(d => !d.open && (account === null || d.account === account))

export const useDrafts = (drafts: Drafts): readonly Draft[] => useSyncExternalStore(drafts.subscribe, () => drafts.items, () => drafts.items)

/**
 * At start: the drafts that were open, each in a Compose window again (`open` opens one by route). Once a page, however
 * often it is asked (hot reload). Gives how many were opened. When they can't be read, it asks again `retryMs` later
 * (and so on), as the mail is.
 */
export async function reopenDrafts(drafts: Drafts, open: (route: string) => void, already: { done: boolean }, retryMs = 5000): Promise<number> {
  if (already.done) return 0
  already.done = true
  const list = await drafts.load().catch(() => {
    already.done = false
    return null
  })
  if (!list) {
    setTimeout(() => void reopenDrafts(drafts, open, already, retryMs), retryMs)
    return 0
  }
  const reopened = list.filter(d => d.open)
  for (const d of [...reopened].reverse()) open(draftRoute(d.id))
  return reopened.length
}

/** The app's drafts: the service's with real mail; the made-up mail's are kept only while the page is open. */
export const drafts = createDrafts({ backend: SOURCE === 'service' ? serviceBackend() : memoryBackend() })
