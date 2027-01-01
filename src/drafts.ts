/*
 * Drafts (#42): each Compose window's message, saved to Mail's own store a second after typing stops (every five
 * while it doesn't) and at once when the window closes or Mail quits, so a restart loses nothing. Drafts that were
 * open come back in Compose windows at start; the rest are listed in Drafts. The service keeps them in its store
 * (owner-only), and copies each to its account's own Drafts a while after it changes (#43: the service's uploader,
 * not this page). A draft made elsewhere is opened in Compose from the Drafts place; saved here, it names that one
 * (`server`), which the service adopts.
 *
 * A draft goes when its message has been sent (the service forgets it as the send succeeds; `sent` here), on
 * Discard, and when its window closes with nothing in it. A send that fails keeps it. The service keeps a tombstone
 * of each draft removed, so a save still on its way, or a copy here, can't make it again: never once sent (409), and
 * after a Discard (410) unless it is newer than every version written before (Undo; a Discard names the newest
 * revision given out here).
 *
 * A save the service can't take now (away, too slow, a 5xx, 408, 429) is tried again, as the draft is then, after 1 s, 2 s, 5 s
 * and every 10 s while the draft is there; meanwhile its text is copied to the page's own storage (owner-only, in
 * the app's profile), so it survives Mail quitting with the service away, and is saved from there at the next start.
 * The copy is deleted once the service has it. One refused for good (409: sent; 422: its account isn't signed in;
 * 404, 410: gone) isn't tried again. One too large to keep (over MOST_DRAFT_BYTES, the service's 413: #445) isn't sent
 * again until it changes, and Compose says so: it stays listed with what it says here, `flushAll` names it as not
 * saved, and a change that brings it under the limit is saved as any other. A Discard the service can't take now is tried again the same way, in the same
 * order as the draft's saves (so an Undo after it still lands after it), and noted here too (its id and revision), so
 * a quit before the service answers doesn't bring the draft back: the next start makes it before anything is listed.
 * An Undo calls it off.
 *
 * Which version is newest is never left to timing: each version saved carries a revision (`rev`), counted up here,
 * and the service keeps a save only over an older one (an older one is answered with what it keeps). A save answered
 * with a newer version that says something else (written elsewhere) is saved again above it, once for that answer:
 * what this page shows wins. A copy here is used at start only if it is newer than the service's, and only once the
 * service has kept it (one sent or discarded since is dropped); a retry saves the draft as it is then, as a new
 * revision.
 */
import { quietStorage } from './storage'
import { COPY_PREFIXES, copyStorage } from './pageStorage'
import { useSyncExternalStore } from 'react'
import { answerRoute, newMessageRoute } from './compose'
import type { ComposeMode } from './compose'
import { accountsKept, isCopyOf, isSignedOutOf, whenSignedOut } from './accounts'
import type { SignedOut } from './accounts'
import { SOURCE } from './source'
import { threadById } from './store'
import { ME } from './data'
import type { Message, Thread } from './data'

export interface Draft {
  readonly id: string
  /** Its revision: counted up here with each version saved; the service keeps a save only over an older one. */
  readonly rev: number
  /** The address it goes from; null when none is chosen yet. */
  readonly account: string | null
  /** The address it says it is from, when not its account's own (#275); null or absent: the account's. */
  readonly fromAddress?: string | null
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
  /** Its files, in order (sendFiles.ts): each by the id the service keeps it under, or, not kept yet, as what it is to be. */
  readonly attachments: readonly string[]
  /** The send id Compose made, once Send has been pressed (null before): a send after a restart is then a retry, so it goes once. */
  readonly sendId: string | null
  /** In a Compose window (or waiting in the Outbox): opened again at start. False: listed in Drafts. */
  readonly open: boolean
  /** When it was last saved, epoch ms (the service's clock). */
  readonly modifiedAt: number
  /**
   * Opened from a draft made elsewhere (in the account's Drafts: #43), by its message's id: the service adopts that
   * one, so this draft takes its place there rather than becoming a second.
   */
  readonly server?: string | null
  /** A save's only: that one has files, and Compose put them on this one as it opened (#157), so the service may let it go. */
  readonly serverFiles?: boolean
  /**
   * The draft made elsewhere (its message's id) whose Bcc this one hasn't read yet (#254, #257): the sync keeps no Bcc,
   * so Compose reads it from the server as this one opens again, and sends nothing until it has. '' or null: none.
   */
  readonly bccFrom?: string | null
  /**
   * The service's only (a save's is ignored): the draft made elsewhere (its message's id) the service is still to adopt for this
   * one, while its uploader hasn't (#260). The page's `server` isn't given back, so this is how Compose knows, after a
   * restart too, that the two are one window. Null or absent: none.
   */
  readonly adopt?: string | null
  /**
   * The draft made elsewhere (its message's id) this one was opened from, taken over or not. Compose asks after it
   * before it sends (#347). The service keeps the first a save names, and gives it back. Null or absent: none.
   */
  readonly openedFrom?: string | null
  /** Compose can't hold all that one says (`composeKeeps`, `Message.apart`), so this is a second draft, without that: Compose says so (#67). The service gives it back, from `server` (a save's is ignored). */
  readonly apart?: boolean
  /** The service's only (a save's is ignored): why it isn't in its account's Drafts too, in words, when its files are too large (#157). */
  readonly keptHere?: string | null
  /** The service's only (a save's is ignored): another device may have sent it (#179). Send asks first. */
  readonly maybeSent?: boolean
}

/** A draft as Compose reads it: its revision is given as it is saved. */
export type DraftInput = Omit<Draft, 'rev'> & { readonly rev?: number }

/** Where drafts are kept: the service, or (the made-up mail, and tests) memory. */
export interface DraftBackend {
  list(): Promise<Draft[]>
  /**
   * The draft as kept: this one, or (its `rev` not newer) the newer one kept already. Null when it is refused for good
   * (409: its message was sent; 422: its account isn't signed in; 404, 410: it is gone; one the service can't keep).
   * Rejects (`NotSavedYet`) when it couldn't be saved now (away, too slow, a 5xx, 408, 429): tried again; and
   * (`TooLarge`) when it is too large to keep (413): tried again only once it changes.
   */
  save(draft: Draft): Promise<Draft | null>
  /**
   * Discard (or forget one sent): `rev` is the newest revision given out for it, so a save of any version written
   * before, landing late, is refused (410), and only a newer one (Undo) keeps it again. Resolves once the service has
   * answered for it (gone, or never there); rejects (`NotSavedYet`) when it couldn't be asked now: tried again.
   */
  remove(id: string, rev?: number): Promise<void>
}

/** A save that couldn't be made now, and is tried again: the service away, too slow, or failing (5xx, 408, 429). */
export class NotSavedYet extends Error {}

/** A save too large to keep (#445): over MOST_DRAFT_BYTES, or the service's 413. Not tried again until the draft changes. */
export class TooLarge extends Error {}

/**
 * The most a draft may be, saved: the service's own limit (ApiServer.MAX_SEND_BYTES), measured as it measures it, in
 * UTF-8 bytes of the whole save as sent (`JSON.stringify`), every field and its JSON escapes with it. Not JS string
 * length: an "é" is one of those and two bytes.
 */
export const MOST_DRAFT_BYTES = 10 * 1024 * 1024

/** Whether a save's body is over MOST_DRAFT_BYTES: no string is fewer bytes than its length, nor more than three times it. */
export const overLimit = (body: string): boolean =>
  body.length > MOST_DRAFT_BYTES || (body.length * 3 > MOST_DRAFT_BYTES && new TextEncoder().encode(body).length > MOST_DRAFT_BYTES)

/** How long a save waits for the service. */
export const SAVE_TIMEOUT_MS = 10_000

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
        // The service would only say 413 for it, once all of it had been sent.
        if (overLimit(body)) throw new TooLarge()
        const signal = AbortSignal.timeout(SAVE_TIMEOUT_MS)
        const res = await fetcher(url(draft.id), { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body, keepalive: body.length < 60_000, signal })
        if (res.ok) return (await res.json()) as Draft
        if (res.status >= 500 || res.status === 408 || res.status === 429) throw new NotSavedYet(`HTTP ${res.status}`)
        if (res.status === 413) throw new TooLarge()
        return null
      } catch (e) {
        throw e instanceof NotSavedYet || e instanceof TooLarge ? e : new NotSavedYet('not reached')
      }
    },
    async remove(id, rev) {
      try {
        const signal = AbortSignal.timeout(SAVE_TIMEOUT_MS)
        const res = await fetcher(rev === undefined ? url(id) : `${url(id)}?rev=${rev}`, { method: 'DELETE', headers: { 'Content-Type': 'application/json' }, signal })
        // Any other answer settles it: removed (200), or nothing there to remove (404, 409, 410); asking again changes nothing.
        if (res.status >= 500 || res.status === 408 || res.status === 429) throw new NotSavedYet(`HTTP ${res.status}`)
      } catch (e) {
        throw e instanceof NotSavedYet ? e : new NotSavedYet('not reached')
      }
    },
  }
}

/**
 * Drafts kept in memory only, gone with the page: the made-up mail's, and the tests'. A removal leaves a tombstone as
 * the service's does after a Discard (a save no newer is refused, a newer one is Undo); it has no sends to tell apart.
 * It keeps none too large for the service (MOST_DRAFT_BYTES), so the made-up mail says so as real mail does.
 */
export function memoryBackend(now = () => Date.now()): DraftBackend & { readonly kept: Map<string, Draft> } {
  const kept = new Map<string, Draft>()
  /** Each removed draft's newest revision written before. */
  const removed = new Map<string, number>()
  return {
    kept,
    list: async () => [...kept.values()].sort((a, b) => b.modifiedAt - a.modifiedAt),
    save: async d => {
      if (overLimit(JSON.stringify(d))) throw new TooLarge()
      const gone = removed.get(d.id)
      if (gone !== undefined && d.rev <= gone) return null
      removed.delete(d.id)
      const before = kept.get(d.id)
      if (before && d.rev <= before.rev) return before
      const saved = { ...d, modifiedAt: now() }
      kept.set(d.id, saved)
      return saved
    },
    remove: async (id, rev = 0) => {
      removed.set(id, Math.max(rev, kept.get(id)?.rev ?? 0, removed.get(id) ?? 0))
      kept.delete(id)
    },
  }
}

/** How long after the last change a draft is saved. */
export const SAVE_AFTER_MS = 1000

/** How long typing without a pause goes unsaved, at most: what a page that dies can lose. */
export const UNSAVED_MS = 5000

/** A failed save is tried again after these, the last repeated while the draft is there. */
export const RETRY_MS: readonly number[] = [1000, 2000, 5000, 10_000]
/** How long to wait after `failed` tries in a row have failed. */
const retryAfter = (failed: number) => RETRY_MS[Math.min(failed, RETRY_MS.length) - 1]

/**
 * Last-resort copies of drafts the service couldn't take: kept until it has, so a draft survives Mail quitting with
 * the service away. Never thrown from (storage full, or none).
 */
export interface LocalCopies {
  put(draft: Draft): void
  remove(id: string): void
  list(): Draft[]
  /** A Discard not yet answered by the service: its draft's id and the revision it names, made at the next start. */
  putRemoval(id: string, rev: number): void
  /** The Discard has been answered: forgotten, unless the one noted names a newer revision than `upTo`. */
  removeRemoval(id: string, upTo?: number): void
  removals(): { id: string; rev: number }[]
}

const COPY_KEY = COPY_PREFIXES.draft
const REMOVAL_KEY = COPY_PREFIXES.removal

/**
 * The copies where the page keeps them (pageStorage.ts): in the desktop app, files of the app's, which signing out
 * deletes (#814); else localStorage, in the browser's profile.
 */
export const pageCopies = (): LocalCopies => {
  const files = copyStorage(['draft', 'removal'], (kind, v) => (kind === 'draft' && isDraft(v) ? v.account : null))
  return storageCopies(files ? () => files : undefined)
}

/** Copies in a Storage: localStorage unless given another. */
export function storageCopies(storage: () => Storage | undefined = () => globalThis.localStorage): LocalCopies {
  const quietly = quietStorage(storage)
  const removalRev = (s: Storage, key: string): number | null => {
    try {
      const v: unknown = JSON.parse(s.getItem(key) ?? '')
      const rev = v && typeof v === 'object' ? (v as Record<string, unknown>).rev : undefined
      return Number.isSafeInteger(rev) && (rev as number) >= 0 ? (rev as number) : null
    } catch {
      return null
    }
  }
  return {
    put: d => quietly(s => s.setItem(COPY_KEY + d.id, JSON.stringify(d)), undefined),
    remove: id => quietly(s => s.removeItem(COPY_KEY + id), undefined),
    putRemoval: (id, rev) => quietly(s => s.setItem(REMOVAL_KEY + id, JSON.stringify({ rev })), undefined),
    removeRemoval: (id, upTo = Infinity) =>
      quietly(s => {
        const rev = removalRev(s, REMOVAL_KEY + id)
        if (rev === null || rev <= upTo) s.removeItem(REMOVAL_KEY + id)
      }, undefined),
    removals: () =>
      quietly(s => {
        const found: { id: string; rev: number }[] = []
        const bad: string[] = []
        for (let i = 0; i < s.length; i++) {
          const key = s.key(i)
          if (!key?.startsWith(REMOVAL_KEY)) continue
          const id = key.slice(REMOVAL_KEY.length)
          const rev = removalRev(s, key)
          if (id && rev !== null) found.push({ id, rev })
          else bad.push(key)
        }
        for (const key of bad) s.removeItem(key)
        return found
      }, []),
    list: () =>
      quietly(s => {
        const found: Draft[] = []
        const bad: string[] = []
        for (let i = 0; i < s.length; i++) {
          const key = s.key(i)
          if (!key?.startsWith(COPY_KEY)) continue
          let d: unknown
          try {
            d = JSON.parse(s.getItem(key) ?? '')
          } catch {
            d = null
          }
          if (isDraft(d) && d.id === key.slice(COPY_KEY.length)) found.push(d)
          else bad.push(key)
        }
        // Not a whole draft as this page writes them (damaged, or from an earlier version): never used, so dropped.
        for (const key of bad) s.removeItem(key)
        return found
      }, []),
  }
}

const DRAFT_KINDS: readonly string[] = ['new', 'reply', 'replyAll', 'forward']
const isString = (v: unknown): v is string => typeof v === 'string'
const isStringOrNull = (v: unknown): v is string | null => v === null || typeof v === 'string'

/** Whether a value read back (a copy in storage) is a whole draft, every field of the right kind. */
export function isDraft(v: unknown): v is Draft {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return false
  const d = v as Record<string, unknown>
  return (
    isString(d.id) && d.id !== '' && Number.isSafeInteger(d.rev) && (d.rev as number) > 0 && isStringOrNull(d.account) &&
    isString(d.kind) && DRAFT_KINDS.includes(d.kind) && isString(d.route) && isStringOrNull(d.threadId) &&
    isStringOrNull(d.inReplyTo) && isString(d.to) && isString(d.cc) && isString(d.bcc) && isString(d.subject) &&
    isString(d.html) && Array.isArray(d.attachments) && d.attachments.every(isString) && isStringOrNull(d.sendId) &&
    typeof d.open === 'boolean' && Number.isFinite(d.modifiedAt) && (d.server === undefined || isStringOrNull(d.server)) && (d.serverFiles === undefined || typeof d.serverFiles === 'boolean') &&
    (d.fromAddress === undefined || isStringOrNull(d.fromAddress)) && (d.bccFrom === undefined || isStringOrNull(d.bccFrom)) && (d.adopt === undefined || isStringOrNull(d.adopt)) && (d.openedFrom === undefined || isStringOrNull(d.openedFrom)) && (d.apart === undefined || typeof d.apart === 'boolean')
  )
}

/** Nothing written in it: no one to send to, no subject, no words, no files. */
export const isBlank = (d: Pick<Draft, 'to' | 'cc' | 'bcc' | 'subject' | 'html' | 'attachments'>): boolean =>
  !d.to.trim() && !d.cc.trim() && !d.bcc.trim() && !d.subject.trim() && !d.attachments.length && !textOf(d.html).trim()

/** Whether two versions of a draft say the same: every field but its revision and time (an address in any case). */
export const sameContent = (a: Draft, b: Draft): boolean =>
  (a.account?.toLowerCase() ?? null) === (b.account?.toLowerCase() ?? null) && (a.fromAddress?.toLowerCase() || null) === (b.fromAddress?.toLowerCase() || null) && a.kind === b.kind && a.route === b.route &&
  a.threadId === b.threadId && a.inReplyTo === b.inReplyTo && a.to === b.to && a.cc === b.cc && a.bcc === b.bcc &&
  a.subject === b.subject && a.html === b.html && a.sendId === b.sendId && a.open === b.open && (a.bccFrom || null) === (b.bccFrom || null) &&
  a.attachments.length === b.attachments.length && a.attachments.every((x, i) => x === b.attachments[i])

/** Plain text as the editor's HTML: each line a paragraph, every character escaped, its indents and columns kept. */
export function textHtml(text: string): string {
  const escape = (s: string) => s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;')
  const spaced = (s: string) => s.replace(/\t/g, '    ').replace(/^ | (?= )/g, '\u00a0')
  return text.split(/\r?\n/).map(line => `<p>${escape(spaced(line))}</p>`).join('')
}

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
 * What a reply was written with (the message it answers, the account it goes from): as when it was written
 * (`before`: kept with its draft, or in its Outbox entry), else the conversation's as it is `now`. So a reply opened
 * again goes as the reply it was, though its conversation isn't loaded or has had a newer message since.
 */
export const asWritten = (before: string | null | undefined, now: string | null | undefined): string | null => before ?? now ?? null

type LiveFields = 'html' | 'attachments' | 'sendId'

/**
 * Compose's draft as it is when read (saved): the fields of its last render, and what changes without one, read then:
 * the body as the editor holds it (typing in it doesn't re-render Compose), its files, and the send id once Send is pressed (Send
 * saves the draft before anything renders again).
 */
export const liveDraft =
  (fields: { readonly current: Omit<DraftInput, LiveFields> }, live: () => Pick<Draft, LiveFields>) =>
  (): DraftInput => ({ ...fields.current, ...live() })

/**
 * The drafts of one app: the list, and each window's saves. Made separately in tests, with their own backend and clock.
 * `accounts` gives the addresses Mail is signed in to (null: not known), so a copy kept here for one signed out since
 * is dropped at start rather than saved.
 */
export function createDrafts({
  backend,
  delay = SAVE_AFTER_MS,
  copies,
  accounts,
}: {
  backend: DraftBackend
  delay?: number
  copies?: LocalCopies
  accounts?: () => Promise<readonly string[] | null>
}) {
  let items: readonly Draft[] = []
  const listeners = new Set<() => void>()
  /** Each draft's change not yet saved: how to read it as it is now. */
  const pending = new Map<string, () => DraftInput>()
  const timers = new Map<string, ReturnType<typeof setTimeout>>()
  /** When each draft's first change not yet saved was made. */
  const changedAt = new Map<string, number>()
  /** Each draft's saves and removal, one after another: a Discard's delete lands before its Undo's save, which it would delete. */
  const chains = new Map<string, Promise<unknown>>()
  /** Drafts discarded or sent: a save still to come for one is dropped. */
  const gone = new Set<string>()
  /** Each draft's saves that failed in a row, for how long to wait before the next try. */
  const failures = new Map<string, number>()
  /** Drafts waiting only for a failed save to be tried again (no change since): not shown as changed again. */
  const retries = new Set<string>()
  /** Each draft's newest revision known: given here to a version saved, or the service's. */
  const revs = new Map<string, number>()
  /** Each draft's newest version saved and not yet answered: copied here if Mail quits before the service answers. */
  const unanswered = new Map<string, Draft>()
  /** The revision of each draft's copy here. */
  const copyRevs = new Map<string, number>()
  /** Each Discard the service couldn't take: when it is tried again, and how many tries failed in a row. */
  const removeTimers = new Map<string, ReturnType<typeof setTimeout>>()
  const removeFailures = new Map<string, number>()
  /** The revision each draft's latest Discard names: an answer to an earlier one (before an Undo) arms no retry. */
  const removeRevs = new Map<string, number>()
  /** Drafts whose newest version is too large to keep (#445): shown as written, not saved, until a change fits. */
  const big = new Set<string>()
  /** Drafts open in Compose, with something written, whose account is signed out of (#866): kept nowhere but there. */
  const accountless = new Set<string>()
  /** Marked too large to keep, or not: its listeners told of the change. */
  const sized = (id: string, tooLarge: boolean) => {
    if (big.has(id) === tooLarge) return
    if (tooLarge) big.add(id)
    else big.delete(id)
    listeners.forEach(l => l())
  }
  /** A Discard waiting to be tried again is called off (Undo): its draft is kept again, above the revision it named. */
  const callOffRemoval = (id: string) => {
    clearTimeout(removeTimers.get(id))
    removeTimers.delete(id)
    removeFailures.delete(id)
    removeRevs.delete(id)
    copies?.removeRemoval(id)
  }

  const known = (id: string, rev: number) => revs.set(id, Math.max(revs.get(id) ?? 0, rev))
  /** The draft as read now, as its next revision. */
  const revise = (id: string, d: DraftInput): Draft => {
    const rev = (revs.get(id) ?? 0) + 1
    revs.set(id, rev)
    return { ...d, rev }
  }
  /**
   * Kept here until the service has it, unless the copy here is as new already. Not one too large to keep (#445): the
   * service would refuse it, and it would take the place of an earlier copy, whose words a crash would then lose. It is
   * marked so at once: its own save may wait behind one the service is slow to answer, longer than quitting does (#454).
   */
  const copy = (d: Draft) => {
    // Not one of an account signed out of: signing out erases the account's data from disk, not only from Mail's view.
    if (!copies || d.rev <= (copyRevs.get(d.id) ?? 0) || isSignedOutOf(d.account)) return
    if (overLimit(JSON.stringify(d))) return sized(d.id, true)
    copies.put({ ...d, modifiedAt: Math.max(d.modifiedAt, Date.now()) })
    copyRevs.set(d.id, d.rev)
  }
  /** The copy here goes once the service has answered for its revision (`upTo`), or at once (Discard, a send). */
  const uncopy = (id: string, upTo = Infinity) => {
    const rev = copyRevs.get(id)
    if (upTo !== Infinity && (rev === undefined || rev > upTo)) return
    copyRevs.delete(id)
    copies?.remove(id)
  }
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
    changedAt.delete(id)
    const read = pending.get(id)
    pending.delete(id)
    if (!read || gone.has(id)) return chains.get(id)?.then(() => {}) ?? Promise.resolve()
    const draft = revise(id, read())
    unanswered.set(id, draft)
    // Shown at once, the service's time following once it is kept; a try again changes nothing to show. The service's
    // `adopt` stays until it answers (#267): not answered, the draft made elsewhere it adopts is still this one.
    const adopt = items.find(x => x.id === id)?.adopt
    if (!retries.delete(id)) put({ ...draft, ...(adopt === undefined ? {} : { adopt }), modifiedAt: Math.max(draft.modifiedAt, Date.now()) })
    /** Answered with a newer version saying something else: this one is saved again above it, once for that answer. */
    let again = false
    const step = chain(id, async () => {
      if (gone.has(id)) return
      let kept: Draft | null
      try {
        kept = await backend.save(draft)
      } catch (e) {
        // A newer version read since is on its way, and is tried again as its own.
        const newer = unanswered.get(id) !== draft
        if (!newer) unanswered.delete(id)
        if (e instanceof TooLarge) {
          // Not kept here either, as the next start would only be refused it again; an earlier copy here (the service
          // away) stays, so a crash keeps those words. Listed as written, and saved again as it changes; one not shown
          // (a copy read at start) is let go, as one refused is.
          failures.delete(id)
          if (copyRevs.get(id) === draft.rev) uncopy(id)
          if (!gone.has(id) && !newer) sized(id, items.some(x => x.id === id))
          return
        }
        if (gone.has(id)) return
        if (!newer) sized(id, false)
        copy(draft)
        if (newer) return
        // Tried again as the draft is then, as a new revision.
        if (!pending.has(id)) {
          pending.set(id, read)
          retries.add(id)
        }
        const failed = (failures.get(id) ?? 0) + 1
        failures.set(id, failed)
        if (!timers.has(id)) timers.set(id, setTimeout(() => void save(id), retryAfter(failed)))
        return
      }
      if (unanswered.get(id) === draft) unanswered.delete(id)
      failures.delete(id)
      // A newer version on its way says for itself.
      if (!unanswered.has(id)) sized(id, false)
      // Kept (this version, or a newer one kept already), or refused for good: a copy no newer isn't needed.
      uncopy(id, draft.rev)
      if (gone.has(id)) return
      if (kept) {
        known(id, kept.rev)
        if (kept.rev > draft.rev && !sameContent(kept, draft)) {
          // Stale: the service holds a newer version written elsewhere (another window, a run whose revisions this
          // page didn't know). What this page shows wins: saved again above it, unless a newer change of its own is
          // waiting or on its way, which goes above it anyway.
          if (!pending.has(id) && !unanswered.has(id)) {
            pending.set(id, read)
            again = true
          }
          return
        }
        // Shown unless a newer version is shown already (read since, on its way).
        if (kept.rev >= (items.find(x => x.id === id)?.rev ?? 0)) put(kept)
      } else if (!pending.has(id) && !unanswered.has(id)) drop(id)
    })
    // Outside the chain (a step waiting on its own chain would wait for ever), and before a flush resolves.
    return step.then(() => (again && pending.get(id) === read && !gone.has(id) && !timers.has(id) ? save(id) : undefined))
  }

  /**
   * Asks the service to remove the draft, after its saves already asked for (the chain). Not answered: tried again
   * after 1 s, 2 s, 5 s, then every 10 s, unless an Undo has called it off; noted here meanwhile, so the next start
   * makes it.
   */
  const removal = (id: string, rev: number): Promise<void> =>
    chain(id, async () => {
      if (!gone.has(id)) return
      try {
        await backend.remove(id, rev)
      } catch {
        if (!gone.has(id) || removeRevs.get(id) !== rev || removeTimers.has(id)) return
        const failed = (removeFailures.get(id) ?? 0) + 1
        removeFailures.set(id, failed)
        removeTimers.set(
          id,
          setTimeout(() => {
            removeTimers.delete(id)
            void removal(id, rev)
          }, retryAfter(failed)),
        )
        return
      }
      if (removeRevs.get(id) === rev) {
        removeFailures.delete(id)
        removeRevs.delete(id)
      }
      // A newer Discard noted since (after an Undo) stays, for its own removal.
      copies?.removeRemoval(id, rev)
    })

  /** Discard: the draft deleted, with any save still to come. */
  const remove = (id: string): Promise<void> => {
    // The newest revision given out, read now: an Undo pressed before this reaches the service is above it.
    const rev = revs.get(id) ?? 0
    gone.add(id)
    clearTimeout(timers.get(id))
    timers.delete(id)
    clearTimeout(removeTimers.get(id))
    removeTimers.delete(id)
    removeFailures.delete(id)
    removeRevs.set(id, rev)
    pending.delete(id)
    changedAt.delete(id)
    failures.delete(id)
    retries.delete(id)
    unanswered.delete(id)
    uncopy(id)
    drop(id)
    sized(id, false)
    // Noted before it is asked for, so a quit while it is on its way still makes it at the next start.
    copies?.putRemoval(id, rev)
    return removal(id, rev)
  }

  return {
    get items() {
      return items
    },
    get: (id: string): Draft | undefined => items.find(d => d.id === id),
    /** The drafts kept, read once at start (and again if asked). */
    async load(): Promise<readonly Draft[]> {
      // Discards the service didn't have when Mail quit: made first, so their drafts are neither listed nor saved again
      // from a copy here. Tried again as any Discard is when the service is still away.
      // One already waiting or on its way this run (load asked again) is left to its own tries.
      const replay = (copies?.removals() ?? []).filter(r => !(gone.has(r.id) && (removeTimers.has(r.id) || chains.has(r.id))))
      for (const r of replay) known(r.id, r.rev)
      // Waited for (each up to SAVE_TIMEOUT_MS): listing before would show a draft about to go.
      await Promise.all(replay.map(r => remove(r.id)))
      const list = await backend.list()
      const signedIn = (await accounts?.().catch(() => null))?.map(a => a.toLowerCase()) ?? null
      // A draft opened again continues from its revision.
      for (const d of list) known(d.id, d.rev)
      // A draft changed here since is newer than what was read.
      const fresh = (id: string) => !pending.has(id) && !gone.has(id) && !items.some(x => x.id === id)
      const listed = list.filter(d => fresh(d.id))
      const theirs = new Map(list.map(d => [d.id, d.rev]))
      const merged: Draft[] = []
      for (const c of copies?.list() ?? []) {
        if (!fresh(c.id)) continue
        // A copy kept here when the service was away (Mail quit before it came back) is used only when newer than the
        // service's: the service may have had it after all, its answer lost. One for an account signed out since
        // couldn't be kept. Either way it is dropped.
        const older = c.rev <= (theirs.get(c.id) ?? 0)
        if (older || (c.account && signedIn && !signedIn.includes(c.account.toLowerCase()))) {
          copies?.remove(c.id)
          continue
        }
        copyRevs.set(c.id, c.rev)
        known(c.id, c.rev)
        // Saved at its own revision, not one above: a copy left of a draft discarded since names no newer one than the
        // Discard did, so it can't pass for an Undo.
        revs.set(c.id, c.rev - 1)
        merged.push(c)
        pending.set(c.id, () => c)
        // Not shown until the service answers: kept, it is shown as kept; refused (sent or discarded since, its
        // account gone), dropped with its copy, never opened.
        retries.add(c.id)
      }
      await Promise.all(merged.map(c => save(c.id)))
      // Not answered (away again): shown from the copy, and tried again.
      const waiting = merged.filter(c => pending.has(c.id) && !items.some(x => x.id === c.id))
      const shown = new Set([...items, ...waiting].map(d => d.id))
      set([...waiting, ...listed.filter(d => !shown.has(d.id)), ...items].sort((a, b) => b.modifiedAt - a.modifiedAt))
      return items
    },
    /**
     * Drops the closed drafts the service no longer has: one changed or sent on another device goes there (#43), and
     * opening it from here would bring it back, to be sent again. One with a save or removal still to come stays, and one
     * too large to keep (a Discard of it undone), which only this page has.
     * Takes the service's `adopt` of the rest, open ones too: one it found it couldn't adopt is a draft of its own (#260);
     * and its `maybeSent`, which it finds out in between saves (#179).
     */
    async refresh(): Promise<void> {
      const settled = (d: Draft) => !d.open && !pending.has(d.id) && !chains.has(d.id) && !big.has(d.id)
      const asked = items.filter(settled)
      const before = new Set(items)
      const listed = await backend.list()
      const held = new Set(listed.map(d => d.id))
      const went = asked.filter(d => !held.has(d.id) && settled(d) && items.includes(d))
      // Not one with a save still to come, on its way, or answered while the list was asked for: its answer says.
      const theirs = new Map(listed.map(d => [d.id, { adopt: d.adopt || null, maybeSent: d.maybeSent === true }]))
      const quiet = (d: Draft) => {
        const now = before.has(d) && !pending.has(d.id) && !chains.has(d.id) && theirs.get(d.id)
        return !!now && (now.adopt !== (d.adopt || null) || now.maybeSent !== (d.maybeSent === true))
      }
      if (went.length || items.some(quiet)) set(items.filter(d => !went.includes(d)).map(d => (quiet(d) ? { ...d, ...theirs.get(d.id) } : d)))
    },
    /** A change to a draft: it is saved `delay` after the last one, UNSAVED_MS after the first at most, as `read` gives it then. */
    change(id: string, read: () => DraftInput) {
      // Undo of a Discard: one not yet made is called off; one on its way lands first, and this is saved above it.
      if (gone.has(id)) callOffRemoval(id)
      gone.delete(id)
      retries.delete(id)
      pending.set(id, read)
      clearTimeout(timers.get(id))
      const first = changedAt.get(id) ?? Date.now()
      changedAt.set(id, first)
      timers.set(id, setTimeout(() => void save(id), Math.max(0, Math.min(delay, first + UNSAVED_MS - Date.now()))))
    },
    /** A draft the service has made (words changed in a message that had gone): listed. */
    add(d: Draft) {
      known(d.id, d.rev)
      put(d)
    },
    /**
     * Saves a draft's change now (its window closing, a send): resolves once it is kept. Copied here until then, as the
     * page can die before the service has it (one save at a time: it may not have been asked yet).
     */
    flush(id: string): Promise<void> {
      const saving = save(id)
      const d = unanswered.get(id)
      if (d && !gone.has(id)) copy(d)
      return saving
    },
    /**
     * Every change not yet saved, now (Mail quitting, the page going), each copied here as it is read, in case the
     * service doesn't answer in time. Resolves once each is kept or has failed, with the ids of those the service
     * didn't take, or hasn't answered for yet: one written on, or saved again above a newer version, since this began;
     * and those too large to keep (#445), which the service hasn't as they are here.
     */
    flushAll(): Promise<string[]> {
      runClosings()
      const saving = [...new Set([...pending.keys(), ...chains.keys()])].map(id => save(id))
      for (const d of unanswered.values()) if (!gone.has(d.id)) copy(d)
      return Promise.all(saving).then(() => {
        // Those asked for since are copied too: Mail may quit before they are answered.
        for (const d of unanswered.values()) if (!gone.has(d.id)) copy(d)
        return [...new Set([...pending.keys(), ...unanswered.keys(), ...big])].filter(id => !gone.has(id))
      })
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
    /** Drafts kept here when the service was away that haven't been read since Mail started ([load]): it may not have them. */
    get unread(): readonly Draft[] {
      return (copies?.list() ?? []).filter(c => !copyRevs.has(c.id) && !gone.has(c.id))
    },
    /** Whether its newest version is too large to keep (#445): Compose says so, and asks before its window closes. */
    tooLarge: (id: string): boolean => big.has(id),
    /** Whether this, saved now as the draft's next revision, would be too large to keep: measured as its save is. */
    tooLargeToSave: (id: string, d: DraftInput): boolean => overLimit(JSON.stringify({ ...d, rev: (revs.get(id) ?? 0) + 1 })),
    /** Compose says whether what is written in the draft is lost with it, its account signed out of (src/keeping.ts). */
    setNoAccount(id: string, is: boolean) {
      if (accountless.has(id) === is) return
      if (is) accountless.add(id)
      else accountless.delete(id)
      listeners.forEach(l => l())
    },
    /** The drafts Compose says so of, by id. */
    get noAccountIds(): readonly string[] {
      return [...accountless]
    },
    /** The drafts too large to keep, by id. */
    get tooLargeIds(): readonly string[] {
      return [...big]
    },
    /**
     * Its window closed with the draft too large to keep, as the person chose (#445): what the service keeps of it, an
     * earlier version, stays, closed, in Drafts; none kept, it goes. What only this page had of it is let go.
     */
    async leaveUnsaved(id: string): Promise<void> {
      // Opened again from Drafts, and written on, before its last save was answered: that says.
      if (!big.has(id) || pending.has(id) || unanswered.has(id)) return
      clearTimeout(timers.get(id))
      timers.delete(id)
      changedAt.delete(id)
      retries.delete(id)
      sized(id, false)
      uncopy(id)
      // After any save of it still on its way. The service away, it leaves the list: what the service has of it, if
      // anything, is listed again at the next start, open, as it was saved. (Caught in the step: a chain never rejects.)
      const kept = await chain(id, () => backend.list().then(l => l.find(d => d.id === id), () => undefined))
      // Discarded, or written on again (opened again from Drafts), since: that says.
      if (gone.has(id) || pending.has(id) || unanswered.has(id) || big.has(id)) return
      if (!kept) return void drop(id)
      known(id, kept.rev)
      put(kept)
      if (!kept.open) return
      pending.set(id, () => ({ ...kept, open: false }))
      await save(id)
    },
    /**
     * The account [out] signed out of: the copies kept here of its drafts go now, not at the next start. A draft says
     * only what its account is called: while another is called that, whose it is can't be told, and it stays.
     */
    forgetAccount(out: SignedOut) {
      for (const c of copies?.list() ?? []) if (isCopyOf(out, c.account)) uncopy(c.id)
    },
    /** Whether a change waits to be saved. */
    get dirty(): boolean {
      return pending.size > 0
    },
    remove,
    /** Whether it was deleted or sent from here, and not kept again since. */
    removed: (id: string): boolean => gone.has(id),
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

/** The Compose route that opens a draft made elsewhere (#43), by its message's id. */
export const serverDraftRoute = (messageId: string) => `server-draft:${messageId}`
export const serverDraftOf = (route: string): string | null => (route.startsWith('server-draft:') ? route.slice(13) || null : null)

/**
 * The Compose routes that open the same draft as [route] (#260): a kept draft's, and that of the draft made elsewhere it
 * was opened from, whichever of the two is asked for: the one the service is still to adopt (`adopt`), the one this page
 * names until the service answers (`server`), or `bccFrom` while its Bcc is still to be read. Any other route: itself.
 */
export function sameDraftRoutes(route: string, list: readonly Draft[]): readonly string[] {
  const names = (d: Draft | undefined) => [...new Set([d?.adopt, d?.server, d?.bccFrom].filter((x): x is string => Boolean(x)))]
  const id = draftIdOf(route)
  if (id) return [route, ...names(list.find(x => x.id === id)).map(serverDraftRoute)]
  const elsewhere = serverDraftOf(route)
  if (elsewhere) return [route, ...list.filter(d => names(d).includes(elsewhere)).map(d => draftRoute(d.id))]
  return [route]
}

/**
 * Whether [other] opens the same draft as [route] only through a kept draft's `adopt` (#267): the service's answer as
 * last read, which the uploader may have taken back since (it found it couldn't adopt that one). Asked again first.
 */
export const sameOnlyThroughAdopt = (route: string, other: string, list: readonly Draft[]): boolean =>
  sameDraftRoutes(route, list).includes(other) && !sameDraftRoutes(route, list.map(d => ({ ...d, adopt: null }))).includes(other)

/** A tag as the service writes it (HtmlSafety: attributes in double quotes), with its name and attributes. */
const TAG = /<\/?([a-z][a-z0-9]*)((?:\s+[a-z-]+(?:="[^"]*")?)*)\s*\/?>/gi
/**
 * What Compose's editor keeps (desk/editor's schema), the wrappers that say nothing, and what only styles the words, which
 * Compose lets go of: colours, fonts, sizes, headings, underlines. Not `center` or `main`, whose words the editor runs
 * into those after them.
 */
const KEPT_TAGS = new Set([
  'html', 'body', 'p', 'div', 'span', 'br', 'blockquote', 'ul', 'ol', 'li', 'a', 'b', 'strong', 'i', 'em',
  'font', 'u', 'small', 'big', 'mark', 'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'address', 'section', 'article', 'header', 'footer', 'code', 'tt', 'abbr',
])
const KEPT_ATTRIBUTE = /^(?:class|id|title|lang|rel|target|style|align|valign|width|height|bgcolor|border|color|face|size)(?:=|$)|^dir="(?:ltr|auto)"$|^href="(?:https?:|mailto:)|^start="\d{1,9}"$|^type="(?:1|disc|circle|square)"$/i
/** A style sheet; and all a draft's styles, its sheets' and its tags' (not a sheet's own tag, which Outlook's web mail hides). */
const SHEET = /<style\b[^>]*>([\s\S]*?)<\/style>/gi
const stylesOf = (html: string) => [...html.matchAll(SHEET)].map(m => m[1]).concat(html.replace(SHEET, '').match(/\sstyle="[^"]*"/gi) ?? []).join('\n')
/** Styles that change what the words say, not how they look: struck out, hidden, raised or lowered, right to left, a list lettered. */
const SAYS = /line-through|display\s*:\s*none|visibility\s*:\s*(?:hidden|collapse)|vertical-align\s*:\s*(?:super|sub)|direction\s*:\s*rtl|[^-]content\s*:|list-style(?:-type)?\s*:[^;"}]*(?:alpha|roman|latin|greek)/i
/** Spaces and line ends kept as written: they say something only where there are some a page would run together. */
const SPACED = /white-space(?:-collapse)?\s*:\s*(?:pre|break-spaces)/i

/**
 * Whether Compose holds all that a draft's HTML says: its tags and attributes are all ones it keeps, or only style the
 * words, which is let go of so that there is one draft, not two. Anything else (a picture, a table, a tag not thought
 * of, what the service dropped: `data-dropped`) is something a copy of it would lose.
 */
export function composeKeeps(html: string): boolean {
  const styles = stylesOf(html)
  let kept = !SAYS.test(styles)
  // A list's or an item's start, nothing in it yet: a list or a quote there, Compose takes out of the list, which it cuts in two.
  let bare = false
  let end = 0
  const body = html.replace(SHEET, '')
  const rest = body.replace(TAG, (tag: string, name: string, attributes: string, at: number) => {
    const n = name.toLowerCase()
    kept &&= KEPT_TAGS.has(n) && (attributes.match(/[a-z-]+(?:="[^"]*")?/gi) ?? []).every(a => KEPT_ATTRIBUTE.test(a))
    if (['p', 'br'].includes(n) || body.slice(end, at).trim()) bare = false
    end = at + tag.length
    if (!tag.startsWith('</')) {
      if (bare && ['ul', 'ol', 'blockquote'].includes(n)) kept = false
      if (['ul', 'ol', 'li'].includes(n)) bare = true
    }
    return ''
  })
  return kept && !rest.includes('<') && !(SPACED.test(styles) && /[\n\t]| {2}/.test(rest.trimEnd()))
}

/** A table's cells, each a line of its own: Compose has no tables, and would put a row's on one line. */
const cellsApart = (html: string) => html.replace(/<t[dh]\b[^>]*>/gi, '$&<div>').replace(/<\/t[dh]>/gi, '</div>$&')

const BLOCK = /^(?:address|article|blockquote|body|center|div|d[dlt]|fig(?:ure|caption)|footer|h[1-6r]|header|li|main|[ou]l|p|pre|section|table|tbody|thead|tfoot|t[rdh]|caption)$/i
/** Whether a block starts (or, looking `back`, ends) before any words or line break from `node` on, among its siblings; null: nothing there. */
function blockNext(node: Node | null, back = false): boolean | null {
  for (let n = node; n; n = back ? n.previousSibling : n.nextSibling) {
    if (n.nodeType === 3 ? !/[^ \t\r\n\f]/.test(n.nodeValue ?? '') : n.nodeType !== 1 || n.nodeName === 'STYLE') continue
    if (n.nodeType === 3 || /^(?:br|img)$/i.test(n.nodeName)) return false
    if (BLOCK.test(n.nodeName)) return true
    const within = blockNext(back ? n.lastChild : n.firstChild, back)
    if (within !== null) return within
  }
  return null
}

/**
 * A draft made elsewhere's HTML with its lines as a browser draws them, for Compose's editor, which otherwise draws an
 * empty line for each wrapper around other blocks (the service's own is one, so each time a draft was opened added one)
 * and for a <br> before a block, and runs words together at one that ends a <font>. Needs a page's DOM.
 */
export function editorLines(html: string): string {
  const { body } = new DOMParser().parseFromString(html, 'text/html')
  const become = (el: Element, name: string) => {
    const to = body.ownerDocument.createElement(name)
    for (const a of el.attributes) to.setAttribute(a.name, a.value)
    to.append(...el.childNodes)
    el.replaceWith(to)
  }
  // Words drawn as a block are a line of their own, whatever their tag.
  for (const el of body.querySelectorAll<HTMLElement>('[style]')) {
    if (BLOCK.test(el.nodeName) || !/^(?:block|table|flex|grid|list-item)$/.test(el.style.display)) continue
    const line = body.ownerDocument.createElement('div')
    el.replaceWith(line)
    line.append(el)
  }
  // Set back from bold: the editor knows it by its number (a <b> so styled, by its name).
  for (const el of body.querySelectorAll<HTMLElement>('[style]')) if (el.nodeName !== 'B' && el.style.fontWeight === 'normal') el.style.fontWeight = '400'
  // Inline, as a <span> is, which the editor knows to be; and blocks it doesn't know to be.
  for (const el of body.querySelectorAll('font, big, mark, tt, ins, del, strike, kbd, samp, var')) become(el, 'span')
  for (const el of body.querySelectorAll('center, main')) become(el, 'div')
  // A <div> with nothing in it draws no line, nor does one around other blocks, only its words do: to the editor, a section.
  for (const el of body.querySelectorAll('div')) if (blockNext(el.firstChild) === null) become(el, 'section')
  const ends: [Element, boolean][] = []
  for (const br of body.querySelectorAll('br')) {
    /** What is beside it on its line: words or another break (false), a block, or its own block's edge (null). */
    const beside = (back: boolean): boolean | null => {
      for (let n: Node = br; ; n = n.parentNode!) {
        const found = blockNext(back ? n.previousSibling : n.nextSibling, back)
        if (found !== null || BLOCK.test(n.parentNode!.nodeName)) return found
      }
    }
    const before = beside(true)
    const after = beside(false)
    // One that ends a line of words draws none; one alone between blocks, or in an item, is an empty line.
    if (after !== false) ends.push([br, before !== false && ((before ?? after) !== null || !br.closest('p'))])
  }
  for (const [br, alone] of ends) {
    if (alone) br.replaceWith(body.ownerDocument.createElement('p'))
    // Last in its block, the editor drops it itself: left, so the one before it isn't taken for the last.
    else if (br.nextSibling || !BLOCK.test(br.parentNode!.nodeName)) br.remove()
  }
  for (const el of body.querySelectorAll('div')) if ([...el.querySelectorAll('*')].some(e => BLOCK.test(e.nodeName))) become(el, 'section')
  return body.innerHTML
}

/**
 * The Compose route of a draft made elsewhere: a reply's, in its own account, to the message it answers when that
 * account holds it (`written.answers`), else a new message's.
 */
export function elsewhereRoute({ thread, message }: { readonly thread: Thread; readonly message: Message }): string {
  const answers = message.written?.answers
  return answers && thread.account ? answerRoute('reply', answers.thread, thread.account, threadById(answers.thread)?.mailbox === 'spam') : newMessageRoute(thread.account ?? null)
}

/** How a draft names a received file it is to have (`received:<its id>`), until it is fetched (sendFiles.ts). */
export const RECEIVED = 'received:'

/**
 * Compose's fields from a draft made elsewhere (#43), [held] as the store holds its message, and the draft to adopt
 * (`server`): none while its body hasn't come (the snippet), as its copy would put that in place of the whole text; nor
 * when it says anything Compose can't hold (`composeKeeps`, `Message.apart`), which the copy would lose: it stays, and this is a second draft.
 */
export function draftFromElsewhere(id: string | null, held: { readonly thread: Thread; readonly message: Message } | undefined) {
  if (!id || !held) return undefined
  const m = held.message
  const cc = (m.cc ?? []).filter(p => p !== ME)
  const apart = m.apart === true || !composeKeeps(m.html ?? '')
  const server = m.loaded === false || apart ? null : id
  return {
    server,
    ...(apart ? { apart } : {}),
    ...(server && m.attachments?.length ? { serverFiles: true } : {}),
    // Its files, fetched as it opens (#157).
    attachments: (m.attachments ?? []).map(f => RECEIVED + f.id),
    account: held.thread.account ?? null,
    // As its own From says: an alias it was begun from stays, if Mail can send from it.
    fromAddress: m.header?.from?.email.toLowerCase() ?? null,
    route: elsewhereRoute(held),
    // The message it names, whatever has come to its conversation since.
    inReplyTo: m.written?.answers?.id ?? null,
    to: m.written?.to ?? m.to.filter(p => p !== ME && !cc.includes(p)).join(', '),
    cc: m.written?.cc ?? cc.join(', '),
    // Real mail's Bcc isn't here: Compose reads it from the server as it opens (draftBcc), and sends nothing until it has.
    bcc: m.written?.bcc ?? '',
    subject: m.written?.subject ?? held.thread.subject,
    html: m.html ? cellsApart(m.html) : textHtml(m.body),
  }
}

/** Drafts not in a window: what the Drafts place lists, an account's only when one is shown. */
export const closedDrafts = (list: readonly Draft[], account: string | null): readonly Draft[] =>
  list.filter(d => !d.open && (account === null || d.account === account))

export const useDrafts = (drafts: Drafts): readonly Draft[] => useSyncExternalStore(drafts.subscribe, () => drafts.items, () => drafts.items)

/** Whether the draft is too large to keep (#445), as it changes. */
export const useTooLarge = (drafts: Drafts, id: string): boolean => useSyncExternalStore(drafts.subscribe, () => drafts.tooLarge(id), () => drafts.tooLarge(id))

/**
 * At start: the drafts that were open, each in a Compose window again (`open` opens one by route). Once a page, however
 * often it is asked (hot reload). Gives how many were opened. When they can't be read, it asks again `retryMs` later
 * (and so on), as the mail is. `after` is told which were opened.
 */
export async function reopenDrafts(drafts: Drafts, open: (route: string) => void, already: { done: boolean }, after: (opened: readonly Draft[]) => void = () => {}, retryMs = 5000): Promise<number> {
  if (already.done) return 0
  already.done = true
  const list = await drafts.load().catch(() => {
    already.done = false
    return null
  })
  if (!list) {
    setTimeout(() => void reopenDrafts(drafts, open, already, after, retryMs), retryMs)
    return 0
  }
  const reopened = list.filter(d => d.open)
  for (const d of [...reopened].reverse()) open(draftRoute(d.id))
  after(reopened)
  return reopened.length
}

/** The app's drafts: the service's with real mail; the made-up mail's are kept only while the page is open. */
export const drafts = createDrafts(
  SOURCE === 'service'
    ? { backend: serviceBackend(), copies: pageCopies(), accounts: accountsKept }
    : { backend: memoryBackend() },
)
whenSignedOut(out => drafts.forgetAccount(out))
